pub mod api;
pub mod jni_bridge;
pub mod json;
pub mod lyrics;
pub mod models;
pub mod queue;
pub mod sleep;
pub mod taste;

use api::{url_encode, ApiClient};
use json::{escape_json_str, parse_json};
use lyrics::{find_active_line_index, parse_lrc, LyricLine};
use models::{
    parse_audius_response, sort_and_filter_with_taste, tracks_from_json_array,
    tracks_to_json_array, SortMode, Track,
};
use queue::{QueueEngine, RepeatMode};
use sleep::SleepTimer;
use std::sync::{Mutex, OnceLock};
use taste::UserTasteProfile;

pub struct CoreState {
    pub api: ApiClient,
    pub queue: QueueEngine,
    pub sleep: SleepTimer,
    pub taste: UserTasteProfile,
    pub current_lyrics: Vec<LyricLine>,
    pub current_plain_lyrics: String,
    pub last_tracks: Vec<Track>,
}

impl CoreState {
    pub fn new(server_url: &str) -> Self {
        Self {
            api: ApiClient::new(server_url),
            queue: QueueEngine::new(),
            sleep: SleepTimer::new(),
            taste: UserTasteProfile::default(),
            current_lyrics: Vec::new(),
            current_plain_lyrics: String::new(),
            last_tracks: Vec::new(),
        }
    }

    /// Updates the personalized taste profile from the user's Supabase listening history & likes
    /// while preserving previously ingested search habits.
    pub fn ingest_user_history_json(&mut self, raw_json: &str, now_ms: u64) -> usize {
        self.taste.apply_play_history_json(raw_json, now_ms);
        self.taste.history_count
    }

    /// Ingests user's search habits so searched genres/artists get boosted and rarely searched/played
    /// genres get demoted in Discover & Smart Shuffle AI.
    pub fn ingest_search_history_json(&mut self, raw_json: &str) -> usize {
        self.taste.ingest_search_history_json(raw_json)
    }

    /// Loads any JSON array of tracks (YouTube Music scrape or Supabase), merges them into the
    /// Smart Shuffle pool, sorts/filters with user taste, sets them as active list, and returns JSON.
    pub fn ingest_tracks_json(&mut self, raw_json: &str, sort: &str, year: &str) -> String {
        match parse_json(raw_json) {
            Ok(root) => {
                let arr_opt = if root.as_arr().is_some() {
                    Some(&root)
                } else {
                    root.get("tracks").or_else(|| root.get("featured"))
                };
                let parsed = tracks_from_json_array(arr_opt);
                self.queue.merge_pool(&parsed);
                let sorted = sort_and_filter_with_taste(&parsed, SortMode::from_str(sort), year, &self.taste);
                self.last_tracks = sorted.clone();
                format!("{{\"tracks\":{}}}", tracks_to_json_array(&sorted))
            }
            Err(err) => format!("{{\"error\":{}}}", escape_json_str(&err)),
        }
    }

    /// Feeds discovery / catalog tracks into the Smart Shuffle pool and tops up the 10-track batch if active.
    pub fn feed_smart_pool_json(&mut self, raw_json: &str) -> usize {
        let tracks = parse_json(raw_json)
            .ok()
            .map(|r| {
                let arr = if r.as_arr().is_some() {
                    Some(&r)
                } else {
                    r.get("tracks")
                };
                tracks_from_json_array(arr)
            })
            .unwrap_or_default();
        self.queue.feed_smart_pool(tracks, &self.taste)
    }

    /// Parses raw Audius API response directly in Rust and ranks with user taste.
    pub fn ingest_audius_json(&mut self, raw_json: &str, host: &str, sort: &str, year: &str) -> String {
        match parse_audius_response(raw_json, host) {
            Ok(parsed) => {
                let sorted = sort_and_filter_with_taste(&parsed, SortMode::from_str(sort), year, &self.taste);
                self.last_tracks = sorted.clone();
                format!("{{\"tracks\":{}}}", tracks_to_json_array(&sorted))
            }
            Err(err) => format!("{{\"error\":{}}}", escape_json_str(&err)),
        }
    }

    /// Appends standalone Autoplay tracks (from Audius trending/related or on-device SQLite) to queue.
    pub fn append_autoplay_json(&mut self, raw_json: &str, is_audius: bool, host: &str) -> usize {
        let tracks = if is_audius {
            parse_audius_response(raw_json, host).unwrap_or_default()
        } else {
            parse_json(raw_json)
                .ok()
                .map(|r| {
                    let arr = if r.as_arr().is_some() {
                        Some(&r)
                    } else {
                        r.get("tracks")
                    };
                    tracks_from_json_array(arr)
                })
                .unwrap_or_default()
        };
        self.queue.append_autoplay(tracks)
    }

    /// Optional PC Server fetch (used when PC server is online on Wi-Fi / USB).
    pub fn fetch_home_json(&mut self, sort: &str, year: &str) -> String {
        let path = format!("/api/home?sort={}&year={}", url_encode(sort), url_encode(year));
        match self.api.get_json(&path) {
            Ok(root) => {
                let mut raw = tracks_from_json_array(root.get("featured"));
                for t in &mut raw {
                    if t.stream_url.is_empty() {
                        t.stream_url = self.api.stream_url(&t.id);
                    }
                }
                let sorted = sort_and_filter_with_taste(&raw, SortMode::from_str(sort), year, &self.taste);
                self.last_tracks = sorted.clone();
                format!("{{\"featured\":{}}}", tracks_to_json_array(&sorted))
            }
            Err(err) => format!("{{\"error\":{}}}", escape_json_str(&err)),
        }
    }

    pub fn search_json(&mut self, query: &str, sort: &str, year: &str) -> String {
        let path = format!(
            "/api/search?q={}&type=song&sort={}&year={}",
            url_encode(query),
            url_encode(sort),
            url_encode(year)
        );
        match self.api.get_json(&path) {
            Ok(root) => {
                let mut combined = tracks_from_json_array(root.get("local"));
                for t in tracks_from_json_array(root.get("remote")) {
                    if !combined.iter().any(|x| x.id == t.id) {
                        combined.push(t);
                    }
                }
                for t in &mut combined {
                    if t.stream_url.is_empty() {
                        t.stream_url = self.api.stream_url(&t.id);
                    }
                }
                let sorted = sort_and_filter_with_taste(&combined, SortMode::from_str(sort), year, &self.taste);
                self.last_tracks = sorted.clone();
                format!("{{\"tracks\":{}}}", tracks_to_json_array(&sorted))
            }
            Err(err) => format!("{{\"error\":{}}}", escape_json_str(&err)),
        }
    }

    fn resolve_track_stream(&self, track: &Track) -> String {
        if !track.stream_url.is_empty() {
            track.stream_url.clone()
        } else {
            self.api.stream_url(&track.id)
        }
    }

    fn track_play_payload(&self, track: &Track) -> String {
        let url = self.resolve_track_stream(track);
        format!(
            "{{\"track\":{},\"streamUrl\":{}}}",
            track.to_json_string(),
            escape_json_str(&url)
        )
    }

    pub fn play_from_last_list_json(&mut self, index: usize) -> Option<String> {
        let track = self.queue.set_queue_with_taste(self.last_tracks.clone(), index, &self.taste, 0)?;
        Some(self.track_play_payload(&track))
    }

    pub fn jump_queue_json(&mut self, index: usize) -> Option<String> {
        let track = self.queue.jump_to_with_taste(index, &self.taste)?;
        Some(self.track_play_payload(&track))
    }

    pub fn prev_track_json(&mut self) -> Option<String> {
        let track = self.queue.prev_track()?;
        Some(self.track_play_payload(&track))
    }

    pub fn next_track_json(&mut self, from_auto_end: bool) -> Option<String> {
        if from_auto_end && self.sleep.on_track_ended() {
            return Some(r#"{"stoppedBySleep":true}"#.to_string());
        }
        if let Some(t) = self.queue.next_track_with_taste(from_auto_end, &self.taste) {
            return Some(self.track_play_payload(&t));
        }
        None
    }

    pub fn peek_next_track_json(&mut self) -> Option<String> {
        let t = self.queue.peek_next_with_taste(&self.taste)?;
        Some(self.track_play_payload(&t))
    }

    pub fn is_autoplay_enabled(&self) -> bool {
        self.queue.autoplay
    }

    /// Parses synced LRC or plain lyrics from ANY source (LRCLIB direct HTTPS, SQLite cache, or PC server).
    pub fn ingest_lyrics(&mut self, synced_lrc: &str, plain_lyrics: &str) -> String {
        self.current_lyrics = parse_lrc(synced_lrc);
        self.current_plain_lyrics = plain_lyrics.to_string();
        let lines_json: Vec<String> = self
            .current_lyrics
            .iter()
            .map(|l| l.to_json_string())
            .collect();
        format!(
            "{{\"lines\":[{}],\"plain\":{}}}",
            lines_json.join(","),
            escape_json_str(plain_lyrics)
        )
    }

    pub fn active_lyric_index(&self, position_ms: u64) -> isize {
        find_active_line_index(&self.current_lyrics, position_ms)
            .map(|i| i as isize)
            .unwrap_or(-1)
    }

    pub fn toggle_shuffle(&mut self) -> bool {
        self.queue.cycle_shuffle_mode_with_taste(&self.taste, 0) != queue::ShuffleMode::Off
    }

    pub fn cycle_shuffle_mode(&mut self) -> queue::ShuffleMode {
        self.queue.cycle_shuffle_mode_with_taste(&self.taste, 0)
    }

    pub fn set_shuffle_mode(&mut self, mode: &str) -> queue::ShuffleMode {
        self.queue.set_shuffle_mode_with_taste(queue::ShuffleMode::from_str(mode), &self.taste, 0)
    }

    pub fn reshuffle_smart_queue(&mut self, seed_ms: u64) -> usize {
        self.queue.set_shuffle_mode_with_taste(queue::ShuffleMode::SmartAi, &self.taste, seed_ms);
        self.queue.upcoming_count()
    }

    pub fn remove_queue_item(&mut self, index: usize) -> bool {
        self.queue.remove_item_with_taste(index, &self.taste)
    }

    pub fn cycle_repeat(&mut self) -> RepeatMode {
        self.queue.cycle_repeat()
    }
}

static GLOBAL_CORE: OnceLock<Mutex<CoreState>> = OnceLock::new();

pub fn global_core() -> &'static Mutex<CoreState> {
    GLOBAL_CORE.get_or_init(|| Mutex::new(CoreState::new("http://127.0.0.1:3456")))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_track(id: &str, title: &str, year: u16, trend: u64) -> Track {
        Track {
            id: id.into(),
            source: "audius".into(),
            video_id: Some(id.into()),
            stream_url: format!("https://discoveryprovider.audius.co/v1/tracks/{id}/stream"),
            title: title.into(),
            artist: "Tester".into(),
            album: String::new(),
            duration_sec: 200,
            thumbnail_url: String::new(),
            mood: "Electronic".into(),
            release_year: year,
            trend_score: trend,
            trend_label: models::format_compact_count(trend),
            is_liked: false,
            play_count: 0,
            taste_score: 0,
            match_reason: String::new(),
        }
    }

    #[test]
    fn audius_standalone_parser_and_sorting() {
        let raw = r#"{
          "data": [
            {"id":"a1","title":"Night Coding","duration":185,"play_count":152000,"release_date":"2023-05-01","genre":"Electronic","user":{"name":"SynthDev"},"artwork":{"480x480":"https://img/a1.jpg"}},
            {"id":"a2","title":"Viral Beat","duration":210,"play_count":2450000,"release_date":"2026-01-12","genre":"Hip-Hop","user":{"name":"BeatMaker"}}
          ]
        }"#;
        let mut core = CoreState::new("http://127.0.0.1:3456");
        let out = core.ingest_audius_json(raw, "https://discoveryprovider.audius.co", "trend", "all");
        assert!(out.contains("\"Viral Beat\""));
        assert_eq!(core.last_tracks.len(), 2);
        assert_eq!(core.last_tracks[0].id, "aud:a2");
        assert_eq!(core.last_tracks[0].release_year, 2026);
        assert_eq!(core.last_tracks[0].trend_label, "2.5M");
        assert!(core.last_tracks[0].stream_url.contains("/v1/tracks/a2/stream"));
    }

    #[test]
    fn queue_priority_overrides_shuffle_and_autoplay_appends() {
        let mut q = QueueEngine::new();
        q.set_queue(vec![sample_track("1", "One", 2024, 100), sample_track("2", "Two", 2022, 500)], 0);
        q.shuffle = true;
        q.add_to_queue(sample_track("99", "PlayNext", 2025, 900), true);
        assert_eq!(q.next_track(false).unwrap().id, "99");

        let added = q.append_autoplay(vec![sample_track("2", "Dup", 2022, 500), sample_track("100", "Auto", 2026, 300)]);
        assert_eq!(added, 1);
    }

    #[test]
    fn sleep_timer_fadeout_and_end_of_track() {
        let mut st = SleepTimer::new();
        st.set_minutes(1, 10_000);
        let mid = st.tick(67_500);
        assert!(!mid.should_pause);
        assert!((mid.volume_scale - 0.5).abs() < 0.05);
        assert!(st.tick(70_001).should_pause);

        st.set_end_of_track();
        assert!(st.on_track_ended());
        assert!(!st.on_track_ended());
    }

    #[test]
    fn lrc_parser_and_binary_search() {
        let mut core = CoreState::new("http://127.0.0.1:3456");
        let res = core.ingest_lyrics("[00:10.50] First line\n[00:25.00] Second line\n[01:02.100] Third", "");
        assert!(res.contains("Second line"));
        assert_eq!(core.active_lyric_index(5_000), -1);
        assert_eq!(core.active_lyric_index(10_500), 0);
        assert_eq!(core.active_lyric_index(26_000), 1);
        assert_eq!(core.active_lyric_index(99_000), 2);
    }

    #[test]
    fn personalized_taste_algorithm_ranks_user_habits_above_generic_trend() {
        let mut core = CoreState::new("http://127.0.0.1:1");
        let now = 1_750_000_000_000u64;
        // User repeatedly listens to & likes Denny Caknan & Indie 2024 tracks
        let history = r#"[
            {"id":"h1","artist":"Denny Caknan","title":"Kartonyono Medot Janji","mood":"Pop","releaseYear":2024,"isLiked":true,"playCount":18,"lastPlayedAt":1749999000000},
            {"id":"h2","artist":"Raim Laode","title":"Komang","mood":"Indie","releaseYear":2023,"isLiked":true,"playCount":12,"lastPlayedAt":1749950000000}
        ]"#;
        let loaded = core.ingest_user_history_json(history, now);
        assert_eq!(loaded, 2);

        // Candidate list: generic mega-viral song vs Denny Caknan song + local device song (must be filtered out!)
        let candidates = r#"[
            {"id":"yt:viral","source":"youtube","videoId":"viral","title":"Mega Viral Generic","artist":"Random Popstar","mood":"EDM","releaseYear":2012,"trendScore":900000000},
            {"id":"yt:denny","source":"youtube","videoId":"denny","title":"Pundhutna Rembulan","artist":"Denny Caknan","mood":"Pop","releaseYear":2025,"trendScore":8900000},
            {"id":"local:99","source":"local","title":"Voice Note","artist":"Phone","releaseYear":2025,"trendScore":999999999}
        ]"#;
        let out = core.ingest_tracks_json(candidates, "trend", "all");
        // Local device track must be excluded completely
        assert!(!out.contains("Voice Note"));
        assert_eq!(core.last_tracks.len(), 2);
        // Denny Caknan must rank #1 because it matches user's listening taste + trend!
        assert_eq!(core.last_tracks[0].id, "yt:denny");
        assert_eq!(core.last_tracks[0].match_reason, "Artis favorit");
    }

    #[test]
    fn queue_reorder_remove_clear_and_sleep_stop_flag() {
        let mut core = CoreState::new("http://127.0.0.1:1");
        core.queue.set_queue(
            vec![
                sample_track("a", "A", 2024, 10),
                sample_track("b", "B", 2024, 20),
                sample_track("c", "C", 2024, 30),
                sample_track("d", "D", 2024, 40),
            ],
            0,
        );
        // Cannot move current track (index 0)
        assert!(!core.queue.move_item(0, 2));
        // Move index 3 ("d") up to index 1
        assert!(core.queue.move_item(3, 1));
        assert_eq!(core.queue.snapshot().context_upcoming[0].track.id, "d");
        // Promote index 3 ("c") to top priority (Play Next)
        assert!(core.queue.promote_item(3));
        assert_eq!(core.queue.snapshot().priority_upcoming[0].track.id, "c");
        // Remove index 2 ("d")
        assert!(core.queue.remove_item(2));
        assert_eq!(core.queue.snapshot().priority_upcoming.len() + core.queue.snapshot().context_upcoming.len(), 2);
        // Peek next must return top priority track ("c") without advancing current index
        let peeked = core.peek_next_track_json().unwrap();
        assert!(peeked.contains("\"id\":\"c\""));
        assert_eq!(core.queue.current_track().unwrap().id, "a");
        // Sleep timer end_of_track returns explicit stoppedBySleep JSON
        core.sleep.set_end_of_track();
        let stop_res = core.next_track_json(true).unwrap();
        assert!(stop_res.contains("stoppedBySleep"));
        // Clear remaining upcoming tracks
        assert_eq!(core.queue.clear_upcoming(), 2);
        assert!(core.queue.snapshot().context_upcoming.is_empty());
    }

    #[test]
    fn smart_shuffle_ai_prefers_taste_and_matches_peek_next() {
        let mut core = CoreState::new("http://127.0.0.1:1");
        let now = 1_750_000_000_000u64;
        let history = r#"[
            {"id":"h1","artist":"Themilo","title":"Malaikat","mood":"Indie","releaseYear":2024,"isLiked":true,"playCount":20,"lastPlayedAt":1749999000000},
            {"id":"h2","artist":"Hindia","title":"Evaluasi","mood":"Indie","releaseYear":2023,"isLiked":true,"playCount":15,"lastPlayedAt":1749990000000}
        ]"#;
        core.ingest_user_history_json(history, now);

        let mut t0 = sample_track("cur", "Start", 2020, 100);
        t0.artist = "Other".into();
        let mut t1 = sample_track("low1", "Generic Noise", 1995, 50);
        t1.artist = "Random1".into();
        t1.mood = "Metal".into();
        let mut t2 = sample_track("fav1", "Pulang", 2024, 500_000);
        t2.artist = "Themilo".into();
        t2.mood = "Indie".into();
        t2.is_liked = true;
        let mut t3 = sample_track("fav2", "Secukupnya", 2023, 400_000);
        t3.artist = "Hindia".into();
        t3.mood = "Indie".into();
        let mut t4 = sample_track("low2", "Another Generic", 1992, 40);
        t4.artist = "Random2".into();
        t4.mood = "Metal".into();

        core.queue.set_queue(vec![t0, t1, t2, t3, t4], 0);
        assert_eq!(core.set_shuffle_mode("smart_ai").as_str(), "smart_ai");

        // peek_next_track_json MUST match exact track consumed by next_track_json!
        let peeked = core.peek_next_track_json().unwrap();
        assert!(peeked.contains("\"id\":\"fav1\"") || peeked.contains("\"id\":\"fav2\""));
        let played = core.next_track_json(false).unwrap();
        assert_eq!(peeked, played);
    }

    #[test]
    fn smart_shuffle_maintains_10_batch_on_play_delete_and_reshuffles_on_toggle() {
        let mut core = CoreState::new("http://127.0.0.1:1");
        let now = 1_750_000_000_000u64;
        // User listens to Indie & searches Indie/Shoegaze, never listens to Metal
        core.ingest_user_history_json(
            r#"[{"id":"h1","artist":"Themilo","title":"Malaikat","mood":"Indie","releaseYear":2024,"isLiked":true,"playCount":20,"lastPlayedAt":1749999000000}]"#,
            now,
        );
        core.ingest_search_history_json(r#"[{"query":"indie shoegaze","genre":"Indie","count":6}]"#);

        // Build pool of 16 Indie tracks + 6 Metal tracks (rare genre)
        let mut pool = Vec::new();
        for i in 0..16 {
            let mut t = sample_track(&format!("indie_{i}"), &format!("Indie Song {i}"), 2023, 300_000);
            t.artist = format!("IndieBand{i}");
            t.mood = "Indie".into();
            pool.push(t);
        }
        for i in 0..6 {
            let mut t = sample_track(&format!("metal_{i}"), &format!("Metal Song {i}"), 2005, 5_000_000);
            t.artist = format!("MetalBand{i}");
            t.mood = "Metal".into();
            pool.push(t);
        }

        core.queue.merge_pool(&pool);
        core.queue.set_queue_with_taste(vec![pool[0].clone()], 0, &core.taste, 1001);
        core.set_shuffle_mode("smart_ai");

        // 1. Must load EXACTLY 10 upcoming tracks, prioritizing current Indie genre over rare Metal!
        let snap1 = core.queue.snapshot();
        assert_eq!(snap1.upcoming_count, 10);
        let first_batch_ids: Vec<String> = snap1.context_upcoming.iter().map(|e| e.track.id.clone()).collect();
        let indie_count = first_batch_ids.iter().filter(|id| id.starts_with("indie_")).count();
        assert!(indie_count >= 9, "Expected >=9 Indie tracks in 10-track batch, got {indie_count}");

        // 2. Playing 1 track must keep upcoming count at EXACTLY 10 (+1 new track added!)
        let _ = core.next_track_json(false).unwrap();
        assert_eq!(core.queue.snapshot().upcoming_count, 10);

        // 3. Removing 1 track from upcoming queue must immediately replenish back to 10 (and not respawn deleted ID)
        let snap_before_del = core.queue.snapshot();
        let del_entry = &snap_before_del.context_upcoming[2];
        let del_id = del_entry.track.id.clone();
        assert!(core.remove_queue_item(del_entry.index));
        let snap_after_del = core.queue.snapshot();
        assert_eq!(snap_after_del.upcoming_count, 10);
        assert!(!snap_after_del.context_upcoming.iter().any(|e| e.track.id == del_id));

        // 4. Turning Smart Shuffle OFF and back ON must reshuffle into a fresh order!
        core.set_shuffle_mode("off");
        core.reshuffle_smart_queue(999_999);
        let snap_reshuffled = core.queue.snapshot();
        assert_eq!(snap_reshuffled.upcoming_count, 10);
        let reshuffled_ids: Vec<String> = snap_reshuffled.context_upcoming.iter().map(|e| e.track.id.clone()).collect();
        assert_ne!(first_batch_ids, reshuffled_ids);
    }

    #[test]
    fn rare_genres_are_demoted_below_played_and_searched_genres_in_sort() {
        let mut core = CoreState::new("http://127.0.0.1:1");
        let now = 1_750_000_000_000u64;
        core.ingest_user_history_json(
            r#"[{"id":"h1","artist":"LofiArtist","title":"Rain","mood":"Lo-Fi","releaseYear":2024,"isLiked":true,"playCount":15,"lastPlayedAt":1749999000000}]"#,
            now,
        );
        core.ingest_search_history_json(r#"[{"query":"acoustic folk","genre":"Acoustic","count":5}]"#);

        let candidates = r#"[
            {"id":"yt:rare","source":"youtube","videoId":"rare","title":"Brutal Scream","artist":"DeathMetalX","mood":"Metal","releaseYear":2024,"trendScore":50000000},
            {"id":"yt:lofi","source":"youtube","videoId":"lofi","title":"Night Study","artist":"ChillBeat","mood":"Lo-Fi","releaseYear":2024,"trendScore":500000},
            {"id":"yt:ac","source":"youtube","videoId":"ac","title":"Morning Coffee","artist":"FolkGuy","mood":"Acoustic","releaseYear":2024,"trendScore":400000}
        ]"#;
        core.ingest_tracks_json(candidates, "trend", "all");
        assert_eq!(core.last_tracks.len(), 3);
        // Rare Metal genre MUST be demoted to last place despite 100x higher global trendScore!
        assert_eq!(core.last_tracks[2].id, "yt:rare");
    }
}
