use crate::models::Track;
use crate::taste::{split_artists, UserTasteProfile};
use std::collections::{HashSet, VecDeque};

pub const SMART_BATCH_SIZE: usize = 10;
const MAX_SMART_POOL: usize = 400;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ShuffleMode {
    Off,
    Normal,
    SmartAi,
}

impl ShuffleMode {
    pub fn as_str(&self) -> &'static str {
        match self {
            ShuffleMode::Off => "off",
            ShuffleMode::Normal => "normal",
            ShuffleMode::SmartAi => "smart_ai",
        }
    }

    pub fn from_str(s: &str) -> Self {
        match s.trim().to_ascii_lowercase().as_str() {
            "normal" | "on" | "true" => ShuffleMode::Normal,
            "smart" | "smart_ai" | "ai" => ShuffleMode::SmartAi,
            _ => ShuffleMode::Off,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum RepeatMode {
    Off,
    All,
    One,
}

impl RepeatMode {
    pub fn as_str(&self) -> &'static str {
        match self {
            RepeatMode::Off => "off",
            RepeatMode::All => "all",
            RepeatMode::One => "one",
        }
    }
}

#[derive(Debug, Clone)]
pub struct QueueEntry {
    pub index: usize,
    pub track: Track,
    pub is_priority: bool,
    pub is_autoplay: bool,
}

impl QueueEntry {
    pub fn to_json_string(&self) -> String {
        format!(
            "{{\"index\":{},\"track\":{},\"isPriority\":{},\"isAutoplay\":{}}}",
            self.index,
            self.track.to_json_string(),
            self.is_priority,
            self.is_autoplay
        )
    }
}

#[derive(Debug, Clone)]
pub struct QueueSnapshot {
    pub current_index: isize,
    pub current_track: Option<Track>,
    pub priority_upcoming: Vec<QueueEntry>,
    pub context_upcoming: Vec<QueueEntry>,
    pub shuffle: bool,
    pub shuffle_mode: ShuffleMode,
    pub repeat: RepeatMode,
    pub autoplay: bool,
    pub total_len: usize,
    pub upcoming_count: usize,
    pub smart_batch_target: usize,
    pub needs_smart_refill: bool,
}

impl QueueSnapshot {
    pub fn to_json_string(&self) -> String {
        let cur = match &self.current_track {
            Some(t) => t.to_json_string(),
            None => "null".to_string(),
        };
        let prio: Vec<String> = self.priority_upcoming.iter().map(|e| e.to_json_string()).collect();
        let ctx: Vec<String> = self.context_upcoming.iter().map(|e| e.to_json_string()).collect();
        format!(
            "{{\"currentIndex\":{},\"currentTrack\":{},\"priorityUpcoming\":[{}],\"contextUpcoming\":[{}],\"shuffle\":{},\"shuffleMode\":\"{}\",\"repeat\":\"{}\",\"autoplay\":{},\"totalLen\":{},\"upcomingCount\":{},\"smartBatchTarget\":{},\"needsSmartRefill\":{}}}",
            self.current_index,
            cur,
            prio.join(","),
            ctx.join(","),
            self.shuffle,
            self.shuffle_mode.as_str(),
            self.repeat.as_str(),
            self.autoplay,
            self.total_len,
            self.upcoming_count,
            self.smart_batch_target,
            self.needs_smart_refill
        )
    }
}

pub struct QueueEngine {
    items: Vec<Track>,
    current: Option<usize>,
    last_played: Option<Track>,
    priority_ids: HashSet<String>,
    autoplay_ids: HashSet<String>,
    dismissed_ids: HashSet<String>,
    recent_ids: VecDeque<String>,
    smart_pool: Vec<Track>,
    planned_next_index: Option<usize>,
    reshuffle_nonce: u64,
    pub shuffle: bool,
    pub shuffle_mode: ShuffleMode,
    pub repeat: RepeatMode,
    pub autoplay: bool,
    rng_state: u64,
}

impl Default for QueueEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl QueueEngine {
    pub fn new() -> Self {
        Self {
            items: Vec::with_capacity(64),
            current: None,
            last_played: None,
            priority_ids: HashSet::new(),
            autoplay_ids: HashSet::new(),
            dismissed_ids: HashSet::new(),
            recent_ids: VecDeque::with_capacity(20),
            smart_pool: Vec::with_capacity(128),
            planned_next_index: None,
            reshuffle_nonce: 1,
            shuffle: false,
            shuffle_mode: ShuffleMode::Off,
            repeat: RepeatMode::Off,
            autoplay: true,
            rng_state: 0x9E37_79B9_7F4A_7C15,
        }
    }

    fn record_recent(&mut self, id: &str) {
        if id.is_empty() {
            return;
        }
        self.recent_ids.retain(|x| x != id);
        self.recent_ids.push_back(id.to_string());
        while self.recent_ids.len() > 16 {
            self.recent_ids.pop_front();
        }
    }

    fn next_rng(&mut self) -> u64 {
        self.rng_state = self
            .rng_state
            .wrapping_mul(6364136223846793005)
            .wrapping_add(1442695040888963407);
        self.rng_state >> 33
    }

    fn mix_seed(&mut self, seed_ms: u64) {
        self.reshuffle_nonce = self.reshuffle_nonce.wrapping_add(1);
        let salt = seed_ms
            .wrapping_mul(0x517C_C1B7_2722_0A95)
            .wrapping_add(self.reshuffle_nonce.wrapping_mul(0x9E37_79B9_7F4A_7C15));
        self.rng_state ^= salt;
        let _ = self.next_rng();
        let _ = self.next_rng();
    }

    /// Merges candidate tracks into the persistent Smart Shuffle pool (deduplicated, capped at 400).
    pub fn merge_pool(&mut self, tracks: &[Track]) -> usize {
        let mut existing: HashSet<String> = self.smart_pool.iter().map(|t| t.id.clone()).collect();
        let mut added = 0usize;
        for t in tracks {
            if t.source == "local" || t.id.is_empty() {
                continue;
            }
            if existing.insert(t.id.clone()) {
                self.smart_pool.push(t.clone());
                added += 1;
            }
        }
        if self.smart_pool.len() > MAX_SMART_POOL {
            let excess = self.smart_pool.len() - MAX_SMART_POOL;
            self.smart_pool.drain(0..excess);
        }
        added
    }

    pub fn feed_smart_pool(&mut self, tracks: Vec<Track>, taste: &UserTasteProfile) -> usize {
        let added = self.merge_pool(&tracks);
        if self.effective_shuffle_mode() == ShuffleMode::SmartAi {
            self.top_up_smart_batch(taste);
        }
        added
    }

    pub fn upcoming_count(&self) -> usize {
        match self.current {
            Some(c) if c + 1 <= self.items.len() => self.items.len() - (c + 1),
            _ => 0,
        }
    }

    pub fn needs_smart_pool_refill(&self) -> bool {
        if self.effective_shuffle_mode() != ShuffleMode::SmartAi {
            return false;
        }
        if self.upcoming_count() < SMART_BATCH_SIZE {
            return true;
        }
        let active_ids: HashSet<&str> = self.items.iter().map(|t| t.id.as_str()).collect();
        let unused = self
            .smart_pool
            .iter()
            .filter(|t| !active_ids.contains(t.id.as_str()) && !self.dismissed_ids.contains(&t.id))
            .count();
        unused < 12
    }

    pub fn set_shuffle_mode(&mut self, mode: ShuffleMode) -> ShuffleMode {
        let empty = UserTasteProfile::default();
        self.set_shuffle_mode_with_taste(mode, &empty, 0)
    }

    pub fn set_shuffle_mode_with_taste(
        &mut self,
        mode: ShuffleMode,
        taste: &UserTasteProfile,
        seed_ms: u64,
    ) -> ShuffleMode {
        self.shuffle_mode = mode;
        self.shuffle = mode != ShuffleMode::Off;
        self.planned_next_index = None;
        if mode == ShuffleMode::SmartAi {
            // Turning Smart Shuffle AI ON (or re-enabling after OFF) ALWAYS triggers a fresh 10-track reshuffle!
            self.dismissed_ids.clear();
            self.rebuild_smart_batch(taste, seed_ms);
        }
        mode
    }

    pub fn cycle_shuffle_mode(&mut self) -> ShuffleMode {
        let empty = UserTasteProfile::default();
        self.cycle_shuffle_mode_with_taste(&empty, 0)
    }

    pub fn cycle_shuffle_mode_with_taste(
        &mut self,
        taste: &UserTasteProfile,
        seed_ms: u64,
    ) -> ShuffleMode {
        let next = match self.shuffle_mode {
            ShuffleMode::Off => ShuffleMode::Normal,
            ShuffleMode::Normal => ShuffleMode::SmartAi,
            ShuffleMode::SmartAi => ShuffleMode::Off,
        };
        self.set_shuffle_mode_with_taste(next, taste, seed_ms)
    }

    /// Rebuilds the upcoming queue into a fresh 10-track Smart Shuffle AI batch
    /// based on current playing track genre/vibe, last played track, and user taste.
    pub fn rebuild_smart_batch(&mut self, taste: &UserTasteProfile, seed_ms: u64) -> usize {
        self.mix_seed(seed_ms);
        self.planned_next_index = None;
        let cur = match self.current {
            Some(c) if c < self.items.len() => c,
            _ => return 0,
        };

        // Ensure all existing queue items are preserved in smart_pool before reshuffling
        let snapshot_items = self.items.clone();
        self.merge_pool(&snapshot_items);

        // Preserve user-pinned priority tracks (Play Next / manually queued) right after current
        let mut kept_priority = Vec::new();
        for t in self.items.drain((cur + 1)..) {
            if self.priority_ids.contains(&t.id) {
                kept_priority.push(t);
            } else {
                self.autoplay_ids.remove(&t.id);
            }
        }
        for p in kept_priority {
            self.items.push(p);
        }

        self.top_up_smart_batch(taste);
        self.upcoming_count()
    }

    /// Rolling 10-track batch invariant: tops up upcoming tracks to SMART_BATCH_SIZE (10)
    /// whenever 1 track is played or 1 track is removed from the queue!
    pub fn top_up_smart_batch(&mut self, taste: &UserTasteProfile) -> usize {
        if self.effective_shuffle_mode() != ShuffleMode::SmartAi {
            return 0;
        }
        let cur = match self.current {
            Some(c) if c < self.items.len() => c,
            _ => return 0,
        };

        // Keep history compact (trim old played tracks beyond 25 behind current to avoid unbounded RAM)
        if cur > 25 {
            let drop_n = cur - 25;
            self.items.drain(0..drop_n);
            self.current = Some(25);
        }
        let cur = self.current.unwrap_or(0);

        let mut added = 0usize;
        while self.upcoming_count() < SMART_BATCH_SIZE {
            let next_pick = match self.pick_one_smart_candidate(cur, taste) {
                Some(t) => t,
                None => break,
            };
            self.autoplay_ids.insert(next_pick.id.clone());
            self.items.push(next_pick);
            added += 1;
        }
        self.planned_next_index = None;
        added
    }

    fn pick_one_smart_candidate(&mut self, cur: usize, taste: &UserTasteProfile) -> Option<Track> {
        let cur_track = self.items.get(cur).cloned();
        let last_track = self.last_played.clone();

        // Exclude current track, all currently queued upcoming tracks, and explicitly dismissed tracks
        let mut blocked: HashSet<String> = HashSet::new();
        if let Some(ref ct) = cur_track {
            blocked.insert(ct.id.clone());
        }
        for t in self.items.iter().skip(cur + 1) {
            blocked.insert(t.id.clone());
        }

        // Track tail artist in upcoming batch so we avoid back-to-back duplicate artists
        let tail_artist = self
            .items
            .last()
            .map(|t| primary_artist_key(&t.artist))
            .unwrap_or_default();
        let cur_artist = cur_track
            .as_ref()
            .map(|t| primary_artist_key(&t.artist))
            .unwrap_or_default();

        // Count how many times each artist already appears in upcoming 10-track batch (variety cap)
        let mut upcoming_artist_counts: std::collections::HashMap<String, usize> =
            std::collections::HashMap::new();
        for t in self.items.iter().skip(cur + 1) {
            let a = primary_artist_key(&t.artist);
            if !a.is_empty() {
                *upcoming_artist_counts.entry(a).or_insert(0) += 1;
            }
        }

        let mut rng = self.rng_state;
        let mut draw = || -> u64 {
            rng = rng
                .wrapping_mul(6364136223846793005)
                .wrapping_add(1442695040888963407);
            rng >> 33
        };

        let mut scored: Vec<(usize, f64)> = Vec::new();
        for (idx, cand) in self.smart_pool.iter().enumerate() {
            if blocked.contains(&cand.id) || self.dismissed_ids.contains(&cand.id) {
                continue;
            }
            let mut s = taste.score_smart_candidate(cand, cur_track.as_ref(), last_track.as_ref());

            if self.recent_ids.contains(&cand.id) {
                s -= 0.55;
            }
            let cand_art = primary_artist_key(&cand.artist);
            if !cand_art.is_empty() {
                if cand_art == tail_artist {
                    s -= 0.24;
                }
                if cand_art == cur_artist && self.upcoming_count() == 0 {
                    s -= 0.16;
                }
                let count_in_batch = upcoming_artist_counts.get(&cand_art).copied().unwrap_or(0);
                if count_in_batch >= 2 {
                    s -= 0.14 * (count_in_batch as f64);
                }
            }

            // Controlled stochastic jitter so every OFF -> ON reshuffle produces a fresh personal ordering
            let jitter = ((draw() % 1000) as f64 / 1000.0) * 0.14;
            scored.push((idx, s + jitter));
        }

        // If strict filter ran dry (tiny pool), allow non-blocked recent tracks so queue can still stay full
        if scored.is_empty() {
            for (idx, cand) in self.smart_pool.iter().enumerate() {
                if blocked.contains(&cand.id) {
                    continue;
                }
                let s = taste.score_smart_candidate(cand, cur_track.as_ref(), last_track.as_ref());
                let jitter = ((draw() % 1000) as f64 / 1000.0) * 0.12;
                scored.push((idx, s + jitter));
            }
        }
        self.rng_state = rng;

        if scored.is_empty() {
            return None;
        }

        scored.sort_by(|a, b| b.1.partial_cmp(&a.1).unwrap_or(std::cmp::Ordering::Equal));
        let top_k = scored.len().min(3);
        let r = (self.next_rng() % 100) as usize;
        let pick_slot = if top_k == 1 || r < 58 {
            0
        } else if top_k == 2 || r < 86 {
            1
        } else {
            2
        };
        let pool_idx = scored[pick_slot].0;
        Some(self.smart_pool[pool_idx].clone())
    }

    pub fn set_queue(&mut self, tracks: Vec<Track>, start_index: usize) -> Option<Track> {
        let empty = UserTasteProfile::default();
        self.set_queue_with_taste(tracks, start_index, &empty, 0)
    }

    pub fn set_queue_with_taste(
        &mut self,
        tracks: Vec<Track>,
        start_index: usize,
        taste: &UserTasteProfile,
        seed_ms: u64,
    ) -> Option<Track> {
        // Remember previously playing track as last_played for seamless vibe adaptation!
        if let Some(prev_cur) = self.current_track() {
            self.last_played = Some(prev_cur);
        }
        self.merge_pool(&tracks);
        self.items = tracks;
        self.priority_ids.clear();
        self.autoplay_ids.clear();
        self.dismissed_ids.clear();
        self.planned_next_index = None;
        if self.items.is_empty() {
            self.current = None;
            return None;
        }
        let idx = start_index.min(self.items.len() - 1);
        self.current = Some(idx);
        let chosen = self.items.get(idx).cloned();
        if let Some(ref t) = chosen {
            self.record_recent(&t.id);
        }
        if self.effective_shuffle_mode() == ShuffleMode::SmartAi {
            self.rebuild_smart_batch(taste, seed_ms);
        }
        chosen
    }

    pub fn current_track(&self) -> Option<Track> {
        self.current.and_then(|i| self.items.get(i)).cloned()
    }

    pub fn last_played_track(&self) -> Option<Track> {
        self.last_played.clone()
    }

    pub fn add_to_queue(&mut self, track: Track, play_next: bool) {
        self.planned_next_index = None;
        self.merge_pool(std::slice::from_ref(&track));
        if self.items.is_empty() {
            self.items.push(track);
            self.current = Some(0);
            return;
        }
        let cur = self.current.unwrap_or(0);
        self.priority_ids.insert(track.id.clone());
        self.autoplay_ids.remove(&track.id);
        self.dismissed_ids.remove(&track.id);
        if play_next {
            self.items.insert(cur + 1, track);
        } else {
            let mut pos = cur + 1;
            while pos < self.items.len() && self.priority_ids.contains(&self.items[pos].id) {
                pos += 1;
            }
            self.items.insert(pos, track);
        }
    }

    pub fn append_autoplay(&mut self, tracks: Vec<Track>) -> usize {
        self.merge_pool(&tracks);
        if self.effective_shuffle_mode() == ShuffleMode::SmartAi {
            // In Smart AI mode, tracks go into smart_pool and top_up keeps batch strictly at 10!
            return tracks.len();
        }
        let existing: HashSet<String> = self.items.iter().map(|t| t.id.clone()).collect();
        let mut added = 0;
        for t in tracks {
            if !existing.contains(&t.id) {
                self.autoplay_ids.insert(t.id.clone());
                self.items.push(t);
                added += 1;
            }
        }
        added
    }

    pub fn jump_to(&mut self, index: usize) -> Option<Track> {
        let empty = UserTasteProfile::default();
        self.jump_to_with_taste(index, &empty)
    }

    pub fn jump_to_with_taste(&mut self, index: usize, taste: &UserTasteProfile) -> Option<Track> {
        if index >= self.items.len() {
            return None;
        }
        if let Some(prev_cur) = self.current_track() {
            if self.items.get(index).map(|t| t.id.as_str()) != Some(prev_cur.id.as_str()) {
                self.last_played = Some(prev_cur);
            }
        }
        self.current = Some(index);
        self.planned_next_index = None;
        if let Some(t) = self.items.get(index).cloned() {
            self.priority_ids.remove(&t.id);
            self.autoplay_ids.remove(&t.id);
            self.record_recent(&t.id);
            if self.effective_shuffle_mode() == ShuffleMode::SmartAi {
                // Playing 1 track reduces upcoming 10 -> 9, immediately replenish +1 back to 10!
                self.top_up_smart_batch(taste);
            }
            return Some(t);
        }
        None
    }

    pub fn move_item(&mut self, from: usize, to: usize) -> bool {
        let cur = match self.current {
            Some(c) => c,
            None => return false,
        };
        if from <= cur || to <= cur || from >= self.items.len() || to >= self.items.len() || from == to {
            return false;
        }
        self.planned_next_index = None;
        let target_is_priority = self.priority_ids.contains(&self.items[to].id);
        let item = self.items.remove(from);
        if target_is_priority {
            self.priority_ids.insert(item.id.clone());
        } else if !self.priority_ids.contains(&item.id) {
            self.priority_ids.remove(&item.id);
        }
        self.items.insert(to, item);
        true
    }

    pub fn promote_item(&mut self, index: usize) -> bool {
        let cur = match self.current {
            Some(c) => c,
            None => return false,
        };
        if index <= cur || index >= self.items.len() {
            return false;
        }
        self.planned_next_index = None;
        let item = self.items.remove(index);
        self.priority_ids.insert(item.id.clone());
        self.autoplay_ids.remove(&item.id);
        self.items.insert(cur + 1, item);
        true
    }

    pub fn remove_item(&mut self, index: usize) -> bool {
        let empty = UserTasteProfile::default();
        self.remove_item_with_taste(index, &empty)
    }

    pub fn remove_item_with_taste(&mut self, index: usize, taste: &UserTasteProfile) -> bool {
        let cur = match self.current {
            Some(c) => c,
            None => return false,
        };
        if index <= cur || index >= self.items.len() {
            return false;
        }
        self.planned_next_index = None;
        let removed = self.items.remove(index);
        self.priority_ids.remove(&removed.id);
        self.autoplay_ids.remove(&removed.id);
        self.dismissed_ids.insert(removed.id);
        if self.effective_shuffle_mode() == ShuffleMode::SmartAi {
            // Removing 1 track drops upcoming 10 -> 9, immediately replenish +1 back to 10!
            self.top_up_smart_batch(taste);
        }
        true
    }

    pub fn clear_upcoming(&mut self) -> usize {
        let cur = match self.current {
            Some(c) => c,
            None => return 0,
        };
        self.planned_next_index = None;
        let keep = cur + 1;
        if keep >= self.items.len() {
            return 0;
        }
        let removed_count = self.items.len() - keep;
        for t in self.items.drain(keep..) {
            self.priority_ids.remove(&t.id);
            self.autoplay_ids.remove(&t.id);
        }
        removed_count
    }

    pub fn all_tracks_json(&self) -> String {
        crate::models::tracks_to_json_array(&self.items)
    }

    pub fn cycle_repeat(&mut self) -> RepeatMode {
        self.planned_next_index = None;
        self.repeat = match self.repeat {
            RepeatMode::Off => RepeatMode::All,
            RepeatMode::All => RepeatMode::One,
            RepeatMode::One => RepeatMode::Off,
        };
        self.repeat
    }

    fn effective_shuffle_mode(&self) -> ShuffleMode {
        if self.shuffle_mode != ShuffleMode::Off {
            self.shuffle_mode
        } else if self.shuffle {
            ShuffleMode::Normal
        } else {
            ShuffleMode::Off
        }
    }

    /// Computes next track index deterministically so peek_next() and next_track() ALWAYS agree.
    /// In SmartAi mode, upcoming items[cur+1..cur+11] IS the live 10-track AI batch, so cur+1 is always next!
    fn resolve_next_index(&mut self, from_auto_end: bool, taste: &UserTasteProfile) -> Option<usize> {
        if self.items.is_empty() {
            return None;
        }
        let cur = self.current.unwrap_or(0);
        if from_auto_end && self.repeat == RepeatMode::One {
            return Some(cur);
        }
        if cur + 1 < self.items.len() && self.priority_ids.contains(&self.items[cur + 1].id) {
            return Some(cur + 1);
        }

        let mode = self.effective_shuffle_mode();
        if mode == ShuffleMode::SmartAi {
            if self.upcoming_count() < SMART_BATCH_SIZE {
                self.top_up_smart_batch(taste);
            }
            let cur_now = self.current.unwrap_or(0);
            if cur_now + 1 < self.items.len() {
                return Some(cur_now + 1);
            }
            if self.repeat == RepeatMode::All {
                return Some(0);
            }
            return None;
        }

        if let Some(planned) = self.planned_next_index {
            if planned < self.items.len() && (planned != cur || self.items.len() == 1) {
                return Some(planned);
            }
        }

        let chosen = match mode {
            ShuffleMode::Off => {
                if cur + 1 < self.items.len() {
                    Some(cur + 1)
                } else if self.repeat == RepeatMode::All {
                    Some(0)
                } else {
                    None
                }
            }
            ShuffleMode::Normal => {
                if self.items.len() <= 1 {
                    if self.repeat == RepeatMode::All { Some(0) } else { None }
                } else {
                    let mut fresh: Vec<usize> = (0..self.items.len())
                        .filter(|&i| i != cur && !self.recent_ids.contains(&self.items[i].id))
                        .collect();
                    if fresh.is_empty() {
                        fresh = (0..self.items.len()).filter(|&i| i != cur).collect();
                    }
                    let pick = fresh[(self.next_rng() as usize) % fresh.len()];
                    Some(pick)
                }
            }
            ShuffleMode::SmartAi => unreachable!(),
        };

        self.planned_next_index = chosen;
        chosen
    }

    pub fn next_track_with_taste(&mut self, from_auto_end: bool, taste: &UserTasteProfile) -> Option<Track> {
        let next_idx = self.resolve_next_index(from_auto_end, taste)?;
        self.planned_next_index = None;
        self.jump_to_with_taste(next_idx, taste)
    }

    pub fn next_track(&mut self, from_auto_end: bool) -> Option<Track> {
        let empty = UserTasteProfile::default();
        self.next_track_with_taste(from_auto_end, &empty)
    }

    pub fn peek_next_with_taste(&mut self, taste: &UserTasteProfile) -> Option<Track> {
        let next_idx = self.resolve_next_index(true, taste)?;
        self.items.get(next_idx).cloned()
    }

    pub fn peek_next(&mut self) -> Option<Track> {
        let empty = UserTasteProfile::default();
        self.peek_next_with_taste(&empty)
    }

    pub fn prev_track(&mut self) -> Option<Track> {
        if self.items.is_empty() {
            return None;
        }
        let cur = self.current.unwrap_or(0);
        if cur > 0 {
            self.jump_to(cur - 1)
        } else if self.repeat == RepeatMode::All {
            self.jump_to(self.items.len() - 1)
        } else {
            self.items.get(cur).cloned()
        }
    }

    pub fn snapshot(&self) -> QueueSnapshot {
        let cur = self.current;
        let cur_idx = cur.map(|i| i as isize).unwrap_or(-1);
        let mut priority_upcoming = Vec::new();
        let mut context_upcoming = Vec::new();

        if let Some(c) = cur {
            for (idx, t) in self.items.iter().enumerate().skip(c + 1) {
                let is_priority = self.priority_ids.contains(&t.id);
                let is_autoplay = self.autoplay_ids.contains(&t.id);
                let entry = QueueEntry {
                    index: idx,
                    track: t.clone(),
                    is_priority,
                    is_autoplay,
                };
                if is_priority {
                    priority_upcoming.push(entry);
                } else {
                    context_upcoming.push(entry);
                }
            }
        }

        let eff_mode = self.effective_shuffle_mode();
        QueueSnapshot {
            current_index: cur_idx,
            current_track: self.current_track(),
            priority_upcoming,
            context_upcoming,
            shuffle: eff_mode != ShuffleMode::Off,
            shuffle_mode: eff_mode,
            repeat: self.repeat,
            autoplay: self.autoplay,
            total_len: self.items.len(),
            upcoming_count: self.upcoming_count(),
            smart_batch_target: SMART_BATCH_SIZE,
            needs_smart_refill: self.needs_smart_pool_refill(),
        }
    }
}

fn primary_artist_key(raw: &str) -> String {
    split_artists(raw).into_iter().next().unwrap_or_default()
}
