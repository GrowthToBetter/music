use crate::json::parse_json;
use crate::models::Track;
use std::collections::HashMap;

#[derive(Debug, Default, Clone)]
pub struct UserTasteProfile {
    pub artist_weights: HashMap<String, f64>,
    pub mood_weights: HashMap<String, f64>,
    pub decade_weights: HashMap<u16, f64>,
    pub token_weights: HashMap<String, f64>,
    pub search_mood_weights: HashMap<String, f64>,
    pub search_token_weights: HashMap<String, f64>,
    pub max_artist_w: f64,
    pub max_mood_w: f64,
    pub max_decade_w: f64,
    pub max_token_w: f64,
    pub max_search_mood_w: f64,
    pub max_search_token_w: f64,
    pub pref_year_weighted_sum: f64,
    pub pref_year_weight_total: f64,
    pub history_count: usize,
    pub search_history_count: usize,
}

impl UserTasteProfile {
    pub fn has_history(&self) -> bool {
        (self.history_count > 0 && (self.max_artist_w > 0.0 || self.max_mood_w > 0.0 || self.max_token_w > 0.0))
            || (self.search_history_count > 0 && (self.max_search_mood_w > 0.0 || self.max_search_token_w > 0.0))
    }

    pub fn from_history_json(raw_json: &str, now_ms: u64) -> Self {
        let mut prof = Self::default();
        prof.apply_play_history_json(raw_json, now_ms);
        prof
    }

    pub fn apply_play_history_json(&mut self, raw_json: &str, now_ms: u64) {
        self.artist_weights.clear();
        self.mood_weights.clear();
        self.decade_weights.clear();
        self.token_weights.clear();
        self.max_artist_w = 0.0;
        self.max_mood_w = 0.0;
        self.max_decade_w = 0.0;
        self.max_token_w = 0.0;
        self.pref_year_weighted_sum = 0.0;
        self.pref_year_weight_total = 0.0;
        self.history_count = 0;

        let root = match parse_json(raw_json) {
            Ok(v) => v,
            Err(_) => return,
        };
        let arr_opt = if root.as_arr().is_some() {
            Some(&root)
        } else {
            root.get("tracks").or_else(|| root.get("history"))
        };
        let arr = match arr_opt.and_then(|v| v.as_arr()) {
            Some(a) => a,
            None => return,
        };

        for item in arr {
            let is_liked = item.get("isLiked").and_then(|v| v.as_bool()).unwrap_or(false);
            let play_count = item.get("playCount").and_then(|v| v.as_u64()).unwrap_or(0);
            if !is_liked && play_count == 0 {
                continue;
            }
            let last_played_at = item.get("lastPlayedAt").and_then(|v| v.as_u64()).unwrap_or(0);
            let recency = compute_recency_decay(last_played_at, now_ms);
            let w = (if is_liked { 4.5 } else { 0.0 })
                + (1.0 + play_count as f64).ln() * 2.5 * recency
                + 0.5;

            self.history_count += 1;

            if let Some(artist) = item.get("artist").and_then(|v| v.as_str()) {
                for a in split_artists(artist) {
                    let e = self.artist_weights.entry(a).or_insert(0.0);
                    *e += w;
                    if *e > self.max_artist_w {
                        self.max_artist_w = *e;
                    }
                }
            }

            if let Some(mood) = item.get("mood").and_then(|v| v.as_str()) {
                let m = normalize_genre(mood);
                if !m.is_empty() {
                    let e = self.mood_weights.entry(m).or_insert(0.0);
                    *e += w;
                    if *e > self.max_mood_w {
                        self.max_mood_w = *e;
                    }
                }
            }

            let year = item.get("releaseYear").and_then(|v| v.as_u64()).unwrap_or(0) as u16;
            if (1950..=2035).contains(&year) {
                self.pref_year_weighted_sum += (year as f64) * w;
                self.pref_year_weight_total += w;
                let decade = (year / 10) * 10;
                let e = self.decade_weights.entry(decade).or_insert(0.0);
                *e += w;
                if *e > self.max_decade_w {
                    self.max_decade_w = *e;
                }
            }

            let title = item.get("title").and_then(|v| v.as_str()).unwrap_or("");
            let artist = item.get("artist").and_then(|v| v.as_str()).unwrap_or("");
            for tok in extract_tokens(title, artist) {
                let e = self.token_weights.entry(tok).or_insert(0.0);
                *e += w * 0.6;
                if *e > self.max_token_w {
                    self.max_token_w = *e;
                }
            }
        }
    }

    /// Ingests user's search habits (queries & genres searched) so frequently searched genres/artists
    /// are boosted and rarely played/searched genres are strongly demoted.
    pub fn ingest_search_history_json(&mut self, raw_json: &str) -> usize {
        self.search_mood_weights.clear();
        self.search_token_weights.clear();
        self.max_search_mood_w = 0.0;
        self.max_search_token_w = 0.0;
        self.search_history_count = 0;

        let root = match parse_json(raw_json) {
            Ok(v) => v,
            Err(_) => return 0,
        };
        let arr = match root.as_arr().or_else(|| root.get("searches").and_then(|v| v.as_arr())) {
            Some(a) => a,
            None => return 0,
        };

        for item in arr {
            let query = item
                .as_str()
                .or_else(|| item.get("query").and_then(|v| v.as_str()))
                .unwrap_or("");
            let genre = item.get("genre").and_then(|v| v.as_str()).unwrap_or("");
            let count = item.get("count").and_then(|v| v.as_u64()).unwrap_or(1).max(1);
            let w = (1.0 + count as f64).ln() * 2.0 + 0.5;

            if query.trim().is_empty() && genre.trim().is_empty() {
                continue;
            }
            self.search_history_count += 1;

            let g_norm = normalize_genre(genre);
            if !g_norm.is_empty() {
                let e = self.search_mood_weights.entry(g_norm).or_insert(0.0);
                *e += w;
                if *e > self.max_search_mood_w {
                    self.max_search_mood_w = *e;
                }
            }

            // Also infer genre keywords directly from search query text
            for inferred in detect_genres_in_text(query) {
                let e = self.search_mood_weights.entry(inferred).or_insert(0.0);
                *e += w * 0.9;
                if *e > self.max_search_mood_w {
                    self.max_search_mood_w = *e;
                }
            }

            for tok in extract_tokens(query, genre) {
                let e = self.search_token_weights.entry(tok).or_insert(0.0);
                *e += w;
                if *e > self.max_search_token_w {
                    self.max_search_token_w = *e;
                }
            }
        }
        self.search_history_count
    }

    pub fn genre_familiarity(&self, track: &Track) -> f64 {
        let g = normalize_genre(&track.mood);
        if g.is_empty() {
            // Check inferred genre from title/artist/album if mood tag is generic
            let mut best = 0.0f64;
            for inf in detect_genres_in_text(&format!("{} {} {}", track.title, track.artist, track.album)) {
                best = best.max(self.lookup_genre_weight(&inf));
            }
            return best;
        }
        self.lookup_genre_weight(&g)
    }

    fn lookup_genre_weight(&self, g: &str) -> f64 {
        let play_aff = if self.max_mood_w > 0.0 {
            self.mood_weights.get(g).copied().unwrap_or(0.0) / self.max_mood_w
        } else {
            0.0
        };
        let search_aff = if self.max_search_mood_w > 0.0 {
            self.search_mood_weights.get(g).copied().unwrap_or(0.0) / self.max_search_mood_w
        } else {
            0.0
        };
        play_aff.max(search_aff).clamp(0.0, 1.0)
    }

    /// Returns true if the user has established listening/search habits and this track belongs
    /// to a specific genre the user rarely plays or searches for.
    pub fn is_rare_genre_for_user(&self, track: &Track) -> bool {
        if !self.has_history() || track.is_liked {
            return false;
        }
        if self.max_mood_w <= 0.0 && self.max_search_mood_w <= 0.0 {
            return false;
        }
        let g = normalize_genre(&track.mood);
        if g.is_empty() {
            return false;
        }
        let genre_fam = self.lookup_genre_weight(&g);
        if genre_fam >= 0.14 {
            return false;
        }
        // If user likes/searches this specific artist, don't demote it as a rare genre
        if self.artist_affinity(track) >= 0.18 || self.search_token_affinity(track) >= 0.25 {
            return false;
        }
        true
    }

    fn artist_affinity(&self, track: &Track) -> f64 {
        let mut artist_aff = 0.0f64;
        if self.max_artist_w > 0.0 {
            for a in split_artists(&track.artist) {
                if let Some(&w) = self.artist_weights.get(&a) {
                    let norm = (w / self.max_artist_w).clamp(0.0, 1.0);
                    if norm > artist_aff {
                        artist_aff = norm;
                    }
                }
            }
        }
        artist_aff
    }

    fn search_token_affinity(&self, track: &Track) -> f64 {
        if self.max_search_token_w <= 0.0 {
            return 0.0;
        }
        let mut best1 = 0.0f64;
        let mut best2 = 0.0f64;
        for tok in extract_tokens(&track.title, &track.artist) {
            if let Some(&w) = self.search_token_weights.get(&tok) {
                let norm = (w / self.max_search_token_w).clamp(0.0, 1.0);
                if norm > best1 {
                    best2 = best1;
                    best1 = norm;
                } else if norm > best2 {
                    best2 = norm;
                }
            }
        }
        if best2 > 0.0 {
            (best1 + best2) * 0.5
        } else {
            best1
        }
    }

    pub fn score_track(&self, track: &Track) -> (f64, &'static str) {
        let trend_norm = ((1.0 + track.trend_score as f64).ln() / 22.0).clamp(0.0, 1.0);
        if !self.has_history() {
            return (trend_norm, "Trending");
        }

        let artist_aff = self.artist_affinity(track);
        let mood_aff = self.genre_familiarity(track);
        let search_tok_aff = self.search_token_affinity(track);

        // Era / year proximity affinity
        let mut era_aff = 0.0f64;
        if track.release_year >= 1950 && self.pref_year_weight_total > 0.0 {
            let pref_year = self.pref_year_weighted_sum / self.pref_year_weight_total;
            let diff = (track.release_year as f64) - pref_year;
            let gauss = (-(diff * diff) / 50.0).exp();
            let decade = (track.release_year / 10) * 10;
            let dec_norm = if self.max_decade_w > 0.0 {
                self.decade_weights.get(&decade).copied().unwrap_or(0.0) / self.max_decade_w
            } else {
                0.0
            };
            era_aff = (gauss * 0.65 + dec_norm * 0.35).clamp(0.0, 1.0);
        }

        // Keyword / style token affinity (top-2 tokens)
        let mut token_aff = 0.0f64;
        if self.max_token_w > 0.0 {
            let mut best1 = 0.0f64;
            let mut best2 = 0.0f64;
            for tok in extract_tokens(&track.title, &track.artist) {
                if let Some(&w) = self.token_weights.get(&tok) {
                    let norm = (w / self.max_token_w).clamp(0.0, 1.0);
                    if norm > best1 {
                        best2 = best1;
                        best1 = norm;
                    } else if norm > best2 {
                        best2 = norm;
                    }
                }
            }
            token_aff = if best2 > 0.0 { (best1 + best2) * 0.5 } else { best1 };
        }

        let taste_score = (artist_aff * 0.40
            + mood_aff * 0.24
            + search_tok_aff * 0.14
            + era_aff * 0.11
            + token_aff * 0.11)
            .clamp(0.0, 1.0);
        let like_bonus = if track.is_liked { 0.08 } else { 0.0 };

        // Strongly demote genres the user rarely plays or searches so they rarely surface!
        let rare_genre_penalty = if self.is_rare_genre_for_user(track) { 0.30 } else { 0.0 };

        let final_score = (taste_score * 0.64 + trend_norm * 0.36 + like_bonus - rare_genre_penalty)
            .clamp(0.0, 1.0);

        let reason = if artist_aff >= 0.45 {
            "Artis favorit"
        } else if search_tok_aff >= 0.45 {
            "Sering dicari"
        } else if taste_score >= 0.40 {
            "Cocok seleramu"
        } else if mood_aff >= 0.45 {
            "Genre favorit"
        } else if era_aff >= 0.65 && track.release_year > 0 {
            "Era favorit"
        } else {
            "Trending"
        };

        (final_score, reason)
    }

    /// Contextual Smart Shuffle AI score blending:
    /// 1. Current playing track genre & vibe (strong anchor)
    /// 2. Last played track genre & vibe (transition momentum)
    /// 3. User's long-term taste + search habits + rare-genre suppression
    pub fn score_smart_candidate(
        &self,
        cand: &Track,
        current: Option<&Track>,
        last_played: Option<&Track>,
    ) -> f64 {
        let (personal, _) = self.score_track(cand);
        let cur_sim = current.map(|c| track_vibe_similarity(c, cand)).unwrap_or(0.0);
        let last_sim = last_played.map(|l| track_vibe_similarity(l, cand)).unwrap_or(0.0);

        let cur_genre_match = current
            .map(|c| genres_match(&c.mood, &cand.mood))
            .unwrap_or(false);
        let last_genre_match = last_played
            .map(|l| genres_match(&l.mood, &cand.mood))
            .unwrap_or(false);

        let mut score = match (current.is_some(), last_played.is_some()) {
            (true, true) => cur_sim * 0.40 + last_sim * 0.20 + personal * 0.40,
            (true, false) => cur_sim * 0.50 + personal * 0.50,
            (false, true) => last_sim * 0.35 + personal * 0.65,
            (false, false) => personal,
        };

        if cur_genre_match {
            score += 0.14;
        } else if last_genre_match {
            score += 0.07;
        }

        // Extra suppression if candidate is a rarely played/searched genre AND does not match active vibe
        if self.is_rare_genre_for_user(cand) && !cur_genre_match && !last_genre_match {
            score -= 0.26;
        }

        if cand.is_liked {
            score += 0.06;
        }

        score
    }
}

pub fn genres_match(a: &str, b: &str) -> bool {
    let ga = normalize_genre(a);
    let gb = normalize_genre(b);
    !ga.is_empty() && !gb.is_empty() && ga == gb
}

pub fn track_vibe_similarity(anchor: &Track, cand: &Track) -> f64 {
    let mut sim = 0.0f64;

    // 1. Genre / mood cohesion (strongest vibe signal)
    let ga = normalize_genre(&anchor.mood);
    let gb = normalize_genre(&cand.mood);
    if !ga.is_empty() && !gb.is_empty() {
        if ga == gb {
            sim += 0.48;
        } else if related_genres(&ga, &gb) {
            sim += 0.24;
        }
    }

    // 2. Era proximity
    if anchor.release_year >= 1950 && cand.release_year >= 1950 {
        let diff = (anchor.release_year as f64 - cand.release_year as f64).abs();
        let era = (-(diff * diff) / 64.0).exp();
        sim += era * 0.20;
    }

    // 3. Shared artist or collaborators
    let a_arts = split_artists(&anchor.artist);
    let b_arts = split_artists(&cand.artist);
    let shared_artist = a_arts.iter().any(|x| b_arts.contains(x));
    if shared_artist {
        sim += 0.18;
    }

    // 4. Shared style / title / album tokens
    let a_toks = extract_tokens(&format!("{} {}", anchor.title, anchor.album), &anchor.artist);
    let b_toks = extract_tokens(&format!("{} {}", cand.title, cand.album), &cand.artist);
    if !a_toks.is_empty() && !b_toks.is_empty() {
        let overlap = a_toks.iter().filter(|t| b_toks.contains(t)).count() as f64;
        let denom = (a_toks.len().min(b_toks.len()) as f64).max(1.0);
        sim += (overlap / denom).clamp(0.0, 1.0) * 0.14;
    }

    sim.clamp(0.0, 1.0)
}

pub fn normalize_genre(raw: &str) -> String {
    let m = raw.trim().to_ascii_lowercase();
    if m.is_empty()
        || m == "trending"
        || m == "untuk kamu"
        || m == "artist"
        || m == "album"
        || m == "all"
        || m == "unknown"
    {
        return String::new();
    }
    if m.contains("lo-fi") || m.contains("lofi") {
        return "lo-fi".to_string();
    }
    if m.contains("k-pop") || m.contains("kpop") {
        return "k-pop".to_string();
    }
    if m.contains("hip-hop") || m.contains("hiphop") || m == "rap" {
        return "hip-hop".to_string();
    }
    if m.contains("game ost") || m == "ost" || m.contains("soundtrack") {
        return "game ost".to_string();
    }
    if m.contains("coding") || m.contains("deep work") || m.contains("ambient") || m.contains("focus") {
        return "coding".to_string();
    }
    if m.contains("dangdut") || m.contains("koplo") || m.contains("jawa") {
        return "koplo".to_string();
    }
    if m.contains("indie") || m.contains("shoegaze") || m.contains("alternative") {
        return "indie".to_string();
    }
    if m.contains("acoustic") || m.contains("akustik") || m.contains("folk") {
        return "acoustic".to_string();
    }
    if m.contains("edm") || m.contains("electronic") || m.contains("synth") || m.contains("house") {
        return "electronic".to_string();
    }
    if m.contains("metal") || m.contains("hardcore") {
        return "metal".to_string();
    }
    if m.contains("rock") || m.contains("punk") {
        return "rock".to_string();
    }
    if m.contains("jazz") || m.contains("soul") || m.contains("r&b") || m.contains("rnb") {
        return "jazz-rnb".to_string();
    }
    if m.contains("pop") {
        return "pop".to_string();
    }
    m
}

fn related_genres(a: &str, b: &str) -> bool {
    const PAIRS: &[(&str, &str)] = &[
        ("indie", "acoustic"),
        ("indie", "rock"),
        ("indie", "pop"),
        ("lo-fi", "coding"),
        ("lo-fi", "jazz-rnb"),
        ("coding", "electronic"),
        ("coding", "game ost"),
        ("pop", "k-pop"),
        ("pop", "koplo"),
        ("pop", "jazz-rnb"),
        ("rock", "metal"),
        ("hip-hop", "jazz-rnb"),
        ("hip-hop", "electronic"),
    ];
    PAIRS.iter().any(|&(x, y)| (a == x && b == y) || (a == y && b == x))
}

fn detect_genres_in_text(text: &str) -> Vec<String> {
    let low = text.to_ascii_lowercase();
    let mut found = Vec::new();
    let candidates = [
        ("lo-fi", &["lofi", "lo-fi", "chillhop"][..]),
        ("indie", &["indie", "shoegaze", "alternative", "senja"][..]),
        ("pop", &["pop", "ballad", "galau"][..]),
        ("koplo", &["koplo", "dangdut", "campursari", "jawa"][..]),
        ("k-pop", &["kpop", "k-pop", "korean"][..]),
        ("coding", &["coding", "synthwave", "ambient", "focus", "study"][..]),
        ("game ost", &["ost", "soundtrack", "game"][..]),
        ("rock", &["rock", "punk", "grunge"][..]),
        ("metal", &["metal", "metalcore", "deathcore"][..]),
        ("hip-hop", &["hiphop", "hip-hop", "rap", "trap"][..]),
        ("electronic", &["edm", "electronic", "techno", "house", "dubstep"][..]),
        ("jazz-rnb", &["jazz", "rnb", "r&b", "soul"][..]),
        ("acoustic", &["acoustic", "akustik", "folk"][..]),
    ];
    for (g, kws) in candidates {
        if kws.iter().any(|kw| low.contains(kw)) {
            found.push(g.to_string());
        }
    }
    found
}

fn compute_recency_decay(last_played_at: u64, now_ms: u64) -> f64 {
    if last_played_at == 0 || now_ms <= last_played_at {
        return 1.0;
    }
    let days = ((now_ms - last_played_at) as f64) / 86_400_000.0;
    (0.35 + 0.65 * (-days / 20.0).exp()).clamp(0.35, 1.0)
}

pub fn split_artists(raw: &str) -> Vec<String> {
    let mut out = Vec::new();
    let norm = raw
        .to_ascii_lowercase()
        .replace(" feat. ", ",")
        .replace(" ft. ", ",")
        .replace(" & ", ",")
        .replace(" x ", ",");
    for part in norm.split(',') {
        let p = part.trim();
        if p.len() >= 2 && p != "unknown artist" {
            out.push(p.to_string());
        }
    }
    out
}

fn extract_tokens(title: &str, artist: &str) -> Vec<String> {
    const STOP: &[&str] = &[
        "the", "and", "for", "with", "from", "you", "official", "video", "audio", "lyric",
        "lyrics", "remix", "version", "live", "feat", "music", "song", "dan", "yang", "dari",
    ];
    let mut out = Vec::new();
    for src in [title, artist] {
        for word in src.split(|c: char| !c.is_alphanumeric()) {
            let w = word.to_ascii_lowercase();
            if w.len() >= 3 && !STOP.contains(&w.as_str()) && !out.contains(&w) {
                out.push(w);
            }
        }
    }
    out
}
