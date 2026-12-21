package id.lokalfm.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Android native HTTPS real-music scraper (ZERO WebView, ZERO local device MP3s, ZERO PC dependency):
 * - Search & Discover: Direct YouTube Music Innertube (WEB_REMIX) — identical catalog to the PC web app
 * - Full-Track Streaming: Direct YouTube VISIONOS audio-only HLS (.m3u8) playable natively in Android MediaPlayer
 * - Unified DB: Shares Supabase PostgreSQL (schema: music) & feeds user listening habits into Rust taste ranker
 * - Optional PC Sync: Automatically uses PC Windows server when enabled & online
 */
public final class StandaloneClient {
    public static final String[] AUDIUS_HOSTS = {
        "https://discoveryprovider.audius.co",
        "https://discoveryprovider2.audius.co",
        "https://discoveryprovider3.audius.co"
    };
    private static volatile String activeAudiusHost = AUDIUS_HOSTS[0];

    public static final String YTM_WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    public static final String VISIONOS_UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15";

    private static volatile String cachedVisitorData = "";
    private static volatile long visitorFetchedAt = 0;
    private static volatile long tasteSyncedAt = 0;

    public static String getActiveAudiusHost() {
        return activeAudiusHost;
    }

    public static String httpGet(String urlStr, int connectMs, int readMs, String ua) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("User-Agent", ua != null ? ua : "LokalFM-Android-Rust/3.0");
        conn.setRequestProperty("Accept", "*/*");
        int code = conn.getResponseCode();
        InputStream in = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        try {
            if (in == null) throw new Exception("HTTP " + code);
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            String body = out.toString("UTF-8");
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            return body;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
            conn.disconnect();
        }
    }

    public static String httpPostJson(String urlStr, String jsonBody, int connectMs, int readMs,
                                      String ua, String extraHeaderName, String extraHeaderVal,
                                      String clientNameId, String clientVer) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("User-Agent", ua != null ? ua : YTM_WEB_UA);
        if (urlStr.contains("music.youtube.com")) {
            conn.setRequestProperty("Origin", "https://music.youtube.com");
            conn.setRequestProperty("Referer", "https://music.youtube.com/");
        }
        if (extraHeaderName != null && extraHeaderVal != null && !extraHeaderVal.isEmpty()) {
            conn.setRequestProperty(extraHeaderName, extraHeaderVal);
        }
        if (clientNameId != null) conn.setRequestProperty("X-YouTube-Client-Name", clientNameId);
        if (clientVer != null) conn.setRequestProperty("X-YouTube-Client-Version", clientVer);

        byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(payload);
        }
        int code = conn.getResponseCode();
        InputStream in = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        try {
            if (in == null) throw new Exception("HTTP " + code);
            ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            String body = out.toString("UTF-8");
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            return body;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) {}
            conn.disconnect();
        }
    }

    public static boolean isPcServerAlive(String baseUrl) {
        if (baseUrl == null || baseUrl.trim().isEmpty()) return false;
        try {
            String resp = httpGet(baseUrl.replaceAll("/+$", "") + "/api/health", 1000, 1200, null);
            return resp.contains("\"ok\":true");
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String fetchWindowsActiveApp(String baseUrl) {
        if (baseUrl == null || baseUrl.trim().isEmpty()) return "";
        try {
            String resp = httpGet(baseUrl.replaceAll("/+$", "") + "/api/windows/state", 1000, 1500, null);
            JSONObject obj = new JSONObject(resp);
            JSONObject active = obj.optJSONObject("activeApp");
            if (active != null) return active.optString("processName", "");
        } catch (Throwable ignored) {}
        return "";
    }

    /**
     * Syncs the user's real Supabase listening history & likes + search habits into Rust's personalized taste engine.
     */
    public static void syncTasteProfile(Context ctx, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - tasteSyncedAt) < 45_000) return;
        if (!RustBridge.isLoaded()) return;
        try {
            String hist = SupabaseMusicRepo.get(ctx).queryUserTasteHistoryJson();
            RustBridge.ingestUserHistoryJson(hist, now);
            syncSearchHabits(ctx);
            tasteSyncedAt = now;
        } catch (Throwable ignored) {}
    }

    /**
     * Records a user search query or clicked genre into local search habit cache and feeds Rust taste ranker
     * so frequently searched genres/artists rise and rarely searched/played genres are demoted.
     */
    public static void recordSearchHabit(Context ctx, String query, String genreHint) {
        if (ctx == null) return;
        String q = query != null ? query.trim().toLowerCase() : "";
        String g = genreHint != null ? genreHint.trim() : "";
        if (q.isEmpty() && g.isEmpty()) return;
        try {
            android.content.SharedPreferences sp = ctx.getApplicationContext()
                .getSharedPreferences("lokalfm_search_habits", Context.MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString("items", "[]"));
            boolean found = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (q.equals(o.optString("query", "")) && g.equalsIgnoreCase(o.optString("genre", ""))) {
                    o.put("count", o.optInt("count", 1) + 1);
                    o.put("ts", System.currentTimeMillis());
                    found = true;
                    break;
                }
            }
            if (!found) {
                JSONObject item = new JSONObject();
                item.put("query", q);
                item.put("genre", g);
                item.put("count", 1);
                item.put("ts", System.currentTimeMillis());
                arr.put(item);
            }
            // Keep most recent 45 search habits compact
            if (arr.length() > 45) {
                JSONArray trimmed = new JSONArray();
                for (int i = arr.length() - 45; i < arr.length(); i++) {
                    trimmed.put(arr.opt(i));
                }
                arr = trimmed;
            }
            String serialized = arr.toString();
            sp.edit().putString("items", serialized).apply();
            if (RustBridge.isLoaded()) {
                RustBridge.ingestSearchHistoryJson(serialized);
            }
        } catch (Throwable ignored) {}
    }

    public static void syncSearchHabits(Context ctx) {
        if (ctx == null || !RustBridge.isLoaded()) return;
        try {
            String raw = ctx.getApplicationContext()
                .getSharedPreferences("lokalfm_search_habits", Context.MODE_PRIVATE)
                .getString("items", "[]");
            RustBridge.ingestSearchHistoryJson(raw);
        } catch (Throwable ignored) {}
    }

    private static synchronized String getFreshVisitorData(boolean forceRefresh) {
        long now = System.currentTimeMillis();
        if (!forceRefresh && !cachedVisitorData.isEmpty() && (now - visitorFetchedAt) < 1_800_000L) {
            return cachedVisitorData;
        }
        try {
            String body = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20250115.01.00\"}}}";
            String raw = httpPostJson("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false",
                body, 4000, 6000, YTM_WEB_UA, null, null, null, null);
            JSONObject obj = new JSONObject(raw);
            JSONObject rc = obj.optJSONObject("responseContext");
            if (rc != null) {
                String vd = rc.optString("visitorData", "");
                if (!vd.isEmpty()) {
                    cachedVisitorData = vd;
                    visitorFetchedAt = now;
                }
            }
        } catch (Throwable ignored) {}
        return cachedVisitorData;
    }

    /**
     * Resolves a full-length YouTube audio-only HLS (.m3u8) stream URL directly via VISIONOS Innertube.
     * Automatically retries once with fresh visitorData if YouTube returns an empty streamingData.
     */
    public static String resolveYouTubeHlsAudioUrl(String videoId) {
        if (videoId == null || videoId.trim().isEmpty()) return "";
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                String vd = getFreshVisitorData(attempt > 0);
                JSONObject client = new JSONObject();
                client.put("clientName", "VISIONOS");
                client.put("clientVersion", "0.1");
                client.put("osName", "visionOS");
                client.put("osVersion", "1.3.21O771");
                client.put("deviceMake", "Apple");
                client.put("deviceModel", "RealityDevice14,1");
                client.put("visitorData", vd);
                client.put("hl", "en");
                client.put("gl", "ID");

                JSONObject ctxObj = new JSONObject();
                ctxObj.put("client", client);
                JSONObject req = new JSONObject();
                req.put("context", ctxObj);
                req.put("videoId", videoId.trim());
                req.put("contentCheckOk", true);
                req.put("racyCheckOk", true);

                String raw = httpPostJson(
                    "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
                    req.toString(), 5000, 10000, VISIONOS_UA,
                    "X-Goog-Visitor-Id", vd, "101", "0.1"
                );
                JSONObject resp = new JSONObject(raw);
                JSONObject sd = resp.optJSONObject("streamingData");
                if (sd == null) continue;
                String hlsMaster = sd.optString("hlsManifestUrl", "");
                if (hlsMaster.isEmpty()) continue;

                String masterText = httpGet(hlsMaster, 5000, 10000, VISIONOS_UA);
                String bestAudioUri = "";
                Pattern uriPat = Pattern.compile("URI=\"([^\"]+)\"");
                for (String line : masterText.split("\n")) {
                    if (line.contains("TYPE=AUDIO") && line.contains("URI=\"")) {
                        Matcher m = uriPat.matcher(line);
                        if (m.find()) bestAudioUri = m.group(1);
                    }
                }
                return !bestAudioUri.isEmpty() ? bestAudioUri : hlsMaster;
            } catch (Throwable ignored) {}
        }
        return "";
    }

    /**
     * Direct YouTube Music Innertube search (WEB_REMIX) — matches the exact catalog of the PC web app!
     */
    public static JSONArray scrapeYouTubeMusicSearch(String query, String moodTag, int limit) {
        JSONArray results = new JSONArray();
        try {
            JSONObject client = new JSONObject();
            client.put("clientName", "WEB_REMIX");
            client.put("clientVersion", "1.20250115.01.00");
            client.put("hl", "en");
            client.put("gl", "ID");

            JSONObject ctxObj = new JSONObject();
            ctxObj.put("client", client);
            JSONObject req = new JSONObject();
            req.put("context", ctxObj);
            req.put("query", query);
            req.put("params", "EgWKAQIIAWoMEAMQBBAJEAoQBRAV"); // Songs filter

            String raw = httpPostJson(
                "https://music.youtube.com/youtubei/v1/search?prettyPrint=false",
                req.toString(), 5000, 12000, YTM_WEB_UA, null, null, null, null
            );
            JSONObject root = new JSONObject(raw);
            Set<String> seen = new HashSet<>();
            walkYtmItems(root, results, seen, moodTag, limit);
        } catch (Throwable ignored) {}
        return results;
    }

    private static void walkYtmItems(Object node, JSONArray out, Set<String> seen, String moodTag, int limit) {
        if (node == null || out.length() >= limit) return;
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length() && out.length() < limit; i++) {
                walkYtmItems(arr.opt(i), out, seen, moodTag, limit);
            }
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject obj = (JSONObject) node;

        JSONObject renderer = obj.optJSONObject("musicResponsiveListItemRenderer");
        if (renderer != null) {
            JSONObject parsed = parseYtmRenderer(renderer, moodTag, out.length());
            if (parsed != null) {
                String id = parsed.optString("id", "");
                if (!id.isEmpty() && seen.add(id)) out.put(parsed);
            }
        }

        Iterator<String> keys = obj.keys();
        while (keys.hasNext() && out.length() < limit) {
            String k = keys.next();
            Object child = obj.opt(k);
            if (child instanceof JSONObject || child instanceof JSONArray) {
                walkYtmItems(child, out, seen, moodTag, limit);
            }
        }
    }

    private static JSONObject parseYtmRenderer(JSONObject r, String moodTag, int rankIdx) {
        try {
            String vid = "";
            JSONObject pid = r.optJSONObject("playlistItemData");
            if (pid != null) vid = pid.optString("videoId", "");
            if (vid.isEmpty()) {
                JSONObject overlay = r.optJSONObject("overlay");
                if (overlay != null) {
                    JSONObject btn = overlay.optJSONObject("musicItemThumbnailOverlayRenderer");
                    if (btn != null) {
                        JSONObject content = btn.optJSONObject("content");
                        JSONObject playBtn = content != null ? content.optJSONObject("musicPlayButtonRenderer") : null;
                        JSONObject nav = playBtn != null ? playBtn.optJSONObject("playNavigationEndpoint") : null;
                        JSONObject watch = nav != null ? nav.optJSONObject("watchEndpoint") : null;
                        if (watch != null) vid = watch.optString("videoId", "");
                    }
                }
            }
            if (vid.isEmpty()) return null;

            JSONArray cols = r.optJSONArray("flexColumns");
            if (cols == null || cols.length() == 0) return null;
            String title = extractRunsText(cols.optJSONObject(0));
            if (title.isEmpty()) return null;

            String artist = "Unknown Artist";
            String album = "";
            int durationSec = 0;
            int releaseYear = 0;
            long trendScore = Math.max(10_000L, 1_500_000L - (rankIdx * 45_000L));

            if (cols.length() > 1) {
                JSONObject col1 = cols.optJSONObject(1);
                JSONObject flex = col1 != null ? col1.optJSONObject("musicResponsiveListItemFlexColumnRenderer") : null;
                JSONObject txt = flex != null ? flex.optJSONObject("text") : null;
                JSONArray runs = txt != null ? txt.optJSONArray("runs") : null;
                if (runs != null) {
                    StringBuilder artistBuf = new StringBuilder();
                    int sepCount = 0;
                    for (int i = 0; i < runs.length(); i++) {
                        JSONObject run = runs.optJSONObject(i);
                        if (run == null) continue;
                        String s = run.optString("text", "").trim();
                        if (s.isEmpty()) continue;
                        if ("•".equals(s) || "·".equals(s)) { sepCount++; continue; }
                        if ("Song".equalsIgnoreCase(s) || "Video".equalsIgnoreCase(s)) continue;

                        int dur = parseDurationSec(s);
                        if (dur > 0) { durationSec = dur; continue; }

                        long plays = parseCompactPlays(s);
                        if (plays > 0) { trendScore = Math.max(trendScore, plays); continue; }

                        if (s.matches("(19|20)\\d{2}")) {
                            releaseYear = Integer.parseInt(s);
                            continue;
                        }

                        if (sepCount == 0) {
                            if (artistBuf.length() > 0 && !s.startsWith(",") && !s.startsWith("&")) artistBuf.append(" ");
                            artistBuf.append(s);
                        } else if (sepCount == 1 && album.isEmpty()) {
                            album = s;
                        }
                    }
                    if (artistBuf.length() > 0) artist = artistBuf.toString().trim();
                }
            }

            // Upgrade thumbnail to crisp 360x360 square Spotify-style cover art
            String thumb = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
            JSONObject thObj = r.optJSONObject("thumbnail");
            JSONObject mtr = thObj != null ? thObj.optJSONObject("musicThumbnailRenderer") : null;
            JSONObject th2 = mtr != null ? mtr.optJSONObject("thumbnail") : null;
            JSONArray thumbs = th2 != null ? th2.optJSONArray("thumbnails") : null;
            if (thumbs != null && thumbs.length() > 0) {
                JSONObject last = thumbs.optJSONObject(thumbs.length() - 1);
                String u = last != null ? last.optString("url", "") : "";
                if (!u.isEmpty()) {
                    thumb = u.replaceAll("=w\\d+-h\\d+.*", "=w360-h360-l90-rj");
                }
            }

            JSONObject o = new JSONObject();
            o.put("id", "yt:" + vid);
            o.put("source", "youtube");
            o.put("videoId", vid);
            o.put("streamUrl", "");
            o.put("title", title);
            o.put("artist", artist);
            o.put("album", album);
            o.put("durationSec", durationSec);
            o.put("thumbnailUrl", thumb);
            o.put("mood", moodTag != null ? moodTag : "");
            o.put("releaseYear", releaseYear);
            o.put("trendScore", trendScore);
            o.put("isLiked", false);
            o.put("playCount", 0);
            return o;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String extractRunsText(JSONObject col) {
        if (col == null) return "";
        JSONObject flex = col.optJSONObject("musicResponsiveListItemFlexColumnRenderer");
        JSONObject txt = flex != null ? flex.optJSONObject("text") : null;
        JSONArray runs = txt != null ? txt.optJSONArray("runs") : null;
        if (runs == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject r = runs.optJSONObject(i);
            if (r != null) sb.append(r.optString("text", ""));
        }
        return sb.toString().trim();
    }

    private static int parseDurationSec(String s) {
        if (!s.matches("\\d{1,2}:\\d{2}(:\\d{2})?")) return 0;
        String[] p = s.split(":");
        try {
            if (p.length == 2) return Integer.parseInt(p[0]) * 60 + Integer.parseInt(p[1]);
            if (p.length == 3) return Integer.parseInt(p[0]) * 3600 + Integer.parseInt(p[1]) * 60 + Integer.parseInt(p[2]);
        } catch (Throwable ignored) {}
        return 0;
    }

    private static long parseCompactPlays(String s) {
        Matcher m = Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*([KMB])\\s*(plays|views)?", Pattern.CASE_INSENSITIVE).matcher(s);
        if (!m.find()) return 0;
        try {
            double v = Double.parseDouble(m.group(1));
            String u = m.group(2).toUpperCase();
            if ("B".equals(u)) return (long) (v * 1_000_000_000L);
            if ("M".equals(u)) return (long) (v * 1_000_000L);
            if ("K".equals(u)) return (long) (v * 1_000L);
        } catch (Throwable ignored) {}
        return 0;
    }

    private static String moodToQuery(String mood) {
        if (mood == null || mood.isEmpty() || "Untuk Kamu".equalsIgnoreCase(mood) || "Trending".equalsIgnoreCase(mood)) {
            return "top hits indonesia global 2025 2026";
        }
        if ("Lo-Fi".equalsIgnoreCase(mood)) return "lofi hip hop chill study beats";
        if ("Coding".equalsIgnoreCase(mood)) return "deep focus synthwave ambient coding music";
        if ("Pop".equalsIgnoreCase(mood)) return "pop indonesia hits populer 2025";
        if ("Indie".equalsIgnoreCase(mood)) return "indie indonesia acoustic chill";
        if ("K-Pop".equalsIgnoreCase(mood)) return "kpop hits trending 2025";
        if ("Game OST".equalsIgnoreCase(mood)) return "epic video game soundtrack ost";
        return mood + " music hits";
    }

    /**
     * Fetches Discover tracks: syncs user taste history from Supabase into Rust, merges shared Supabase tracks
     * + live YouTube Music scrape, and ranks them by personalized user taste + trend!
     */
    public static FetchResult fetchDiscover(Context ctx, String pcUrl, boolean standaloneOnly, String mood, String sort, String year) {
        SupabaseMusicRepo db = SupabaseMusicRepo.get(ctx);
        syncTasteProfile(ctx, false);

        // 1. Optional PC sync if user chose PC+HP mode & PC server is alive
        if (!standaloneOnly && isPcServerAlive(pcUrl)) {
            try {
                String clean = pcUrl.replaceAll("/+$", "");
                String raw = httpGet(clean + "/api/home?sort=" + enc(sort) + "&year=" + enc(year), 2500, 10000, null);
                JSONObject obj = new JSONObject(raw);
                JSONArray featured = obj.optJSONArray("featured");
                if (featured != null && featured.length() > 0) {
                    for (int i = 0; i < featured.length(); i++) {
                        JSONObject t = featured.optJSONObject(i);
                        if (t != null && t.optString("streamUrl", "").isEmpty()) {
                            t.put("streamUrl", clean + "/api/stream/" + enc(t.optString("id")));
                        }
                    }
                    String rustJson = RustBridge.ingestTracksJson(featured.toString(), sort, year);
                    return new FetchResult(rustJson, "PC Sync · Sesuai Seleramu");
                }
            } catch (Throwable ignored) {}
        }

        // 2. Standalone Real YouTube Music + Shared Supabase Catalog ranked by Rust Taste Algorithm!
        JSONArray merged = new JSONArray();
        Set<String> seen = new HashSet<>();

        boolean isForYouOrTrending = mood == null || mood.isEmpty()
            || "Untuk Kamu".equalsIgnoreCase(mood) || "Trending".equalsIgnoreCase(mood);

        // Include shared Supabase tracks first for "Untuk Kamu" / "Trending" so user's taste & web catalog shine
        if (isForYouOrTrending) {
            try {
                JSONArray supa = new JSONArray(db.queryTracksJson("all", null));
                for (int i = 0; i < supa.length(); i++) {
                    JSONObject t = supa.optJSONObject(i);
                    if (t != null && seen.add(t.optString("id", ""))) merged.put(t);
                }
            } catch (Throwable ignored) {}
        }

        // Scrape fresh real YouTube Music tracks for the selected mood
        JSONArray ytm = scrapeYouTubeMusicSearch(moodToQuery(mood), mood, 25);
        if (ytm.length() > 0) {
            db.upsertTracksFromJsonArray(ytm);
            for (int i = 0; i < ytm.length(); i++) {
                JSONObject t = ytm.optJSONObject(i);
                if (t != null && seen.add(t.optString("id", ""))) merged.put(t);
            }
        }

        // Fallback if specific mood scrape failed
        if (merged.length() == 0) {
            try {
                merged = new JSONArray(db.queryTracksJson("all", null));
            } catch (Throwable ignored) {}
        }

        String rustJson = RustBridge.ingestTracksJson(merged.toString(), sort, year);
        String label = isForYouOrTrending ? "Untuk Kamu · Algoritma Selera + Trend" : (mood + " · YouTube Music + Supabase");
        return new FetchResult(rustJson, label);
    }

    /**
     * Searches BOTH Supabase music.tracks AND live YouTube Music Innertube (exact parity with web app!).
     */
    public static FetchResult search(Context ctx, String pcUrl, boolean standaloneOnly, String query, String sort, String year) {
        SupabaseMusicRepo db = SupabaseMusicRepo.get(ctx);
        syncTasteProfile(ctx, false);

        if (!standaloneOnly && isPcServerAlive(pcUrl)) {
            try {
                String clean = pcUrl.replaceAll("/+$", "");
                String raw = httpGet(clean + "/api/search?q=" + enc(query) + "&type=song&sort=" + enc(sort) + "&year=" + enc(year), 2500, 12000, null);
                JSONObject obj = new JSONObject(raw);
                JSONArray combined = new JSONArray();
                Set<String> seen = new HashSet<>();
                appendUnique(combined, obj.optJSONArray("local"), seen, clean);
                appendUnique(combined, obj.optJSONArray("remote"), seen, clean);
                if (combined.length() > 0) {
                    return new FetchResult(RustBridge.ingestTracksJson(combined.toString(), sort, year), "PC Sync · YouTube Music");
                }
            } catch (Throwable ignored) {}
        }

        JSONArray merged = new JSONArray();
        Set<String> seen = new HashSet<>();

        // 1. Live YouTube Music Innertube search (finds ALL real songs just like web app!)
        JSONArray ytm = scrapeYouTubeMusicSearch(query, "", 25);
        if (ytm.length() > 0) {
            db.upsertTracksFromJsonArray(ytm);
            appendUnique(merged, ytm, seen, "");
        }

        // 2. Also merge matching rows from shared Supabase music.tracks (pg_trgm indexed)
        try {
            JSONArray supa = new JSONArray(db.queryTracksJson("all", query));
            appendUnique(merged, supa, seen, "");
        } catch (Throwable ignored) {}

        // For explicit search queries, preserve YouTube Music relevance unless user explicitly picked another sort
        String effectiveSort = "trend".equals(sort) ? "default" : sort;
        String rustJson = RustBridge.ingestTracksJson(merged.toString(), effectiveSort, year);
        return new FetchResult(rustJson, "YouTube Music + Supabase");
    }

    /**
     * Searches YouTube Music for Artists matching the query (WEB_REMIX Artists filter).
     */
    public static JSONArray scrapeYouTubeMusicArtists(String query, int limit) {
        JSONArray out = new JSONArray();
        if (query == null || query.trim().isEmpty()) return out;
        try {
            JSONObject client = new JSONObject();
            client.put("clientName", "WEB_REMIX");
            client.put("clientVersion", "1.20250115.01.00");
            client.put("hl", "en");
            client.put("gl", "ID");

            JSONObject req = new JSONObject();
            req.put("context", new JSONObject().put("client", client));
            req.put("query", query.trim());
            req.put("params", "EgWKAQIgAWoMEAMQBBAJEAoQBRAV"); // Artists filter

            String raw = httpPostJson(
                "https://music.youtube.com/youtubei/v1/search?prettyPrint=false",
                req.toString(), 5000, 10000, YTM_WEB_UA, null, null, null, null
            );
            JSONObject root = new JSONObject(raw);
            Set<String> seen = new HashSet<>();
            walkYtmArtists(root, out, seen, limit);
        } catch (Throwable ignored) {}
        return out;
    }

    private static void walkYtmArtists(Object node, JSONArray out, Set<String> seen, int limit) {
        if (node == null || out.length() >= limit) return;
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length() && out.length() < limit; i++) {
                walkYtmArtists(arr.opt(i), out, seen, limit);
            }
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject obj = (JSONObject) node;
        JSONObject r = obj.optJSONObject("musicResponsiveListItemRenderer");
        if (r != null) {
            try {
                JSONObject nav = r.optJSONObject("navigationEndpoint");
                JSONObject be = nav != null ? nav.optJSONObject("browseEndpoint") : null;
                String bid = be != null ? be.optString("browseId", "") : "";
                JSONArray cols = r.optJSONArray("flexColumns");
                String name = cols != null && cols.length() > 0 ? extractRunsText(cols.optJSONObject(0)) : "";
                String sub = cols != null && cols.length() > 1 ? extractRunsText(cols.optJSONObject(1)) : "Artist";
                String thumb = extractThumbUrl(r.optJSONObject("thumbnail"), 240);
                if (!bid.isEmpty() && !name.isEmpty() && seen.add(bid)) {
                    JSONObject item = new JSONObject();
                    item.put("browseId", bid);
                    item.put("name", name);
                    item.put("subtitle", sub.replace("•", "·"));
                    item.put("thumbnailUrl", thumb);
                    out.put(item);
                }
            } catch (Throwable ignored) {}
        }
        Iterator<String> keys = obj.keys();
        while (keys.hasNext() && out.length() < limit) {
            Object child = obj.opt(keys.next());
            if (child instanceof JSONObject || child instanceof JSONArray) {
                walkYtmArtists(child, out, seen, limit);
            }
        }
    }

    /**
     * Loads a full Spotify-style Artist profile: HD avatar, subtitle, Albums/Singles, and Top Tracks by that artist.
     */
    public static JSONObject fetchArtistProfile(Context ctx, String artistName, String browseId) {
        JSONObject profile = new JSONObject();
        try {
            String cleanName = artistName != null ? artistName.trim() : "";
            String resolvedBid = browseId != null ? browseId.trim() : "";
            String avatar = "";
            String subtitle = "Artis · YouTube Music";

            if (resolvedBid.isEmpty() && !cleanName.isEmpty()) {
                // Split primary artist if multi-artist string (e.g. "Denny Caknan, Happy Asmara")
                String primary = cleanName.split("[,&]|\\bfeat\\.?\\b|\\bft\\.?\\b")[0].trim();
                JSONArray found = scrapeYouTubeMusicArtists(primary.isEmpty() ? cleanName : primary, 3);
                if (found.length() > 0) {
                    JSONObject first = found.optJSONObject(0);
                    if (first != null) {
                        resolvedBid = first.optString("browseId", "");
                        if (!first.optString("name", "").isEmpty()) cleanName = first.optString("name");
                        avatar = first.optString("thumbnailUrl", "");
                        subtitle = first.optString("subtitle", subtitle);
                    }
                }
            }

            JSONArray songs = new JSONArray();
            JSONArray albums = new JSONArray();
            Set<String> seenTrackIds = new HashSet<>();
            Set<String> seenAlbumIds = new HashSet<>();

            if (!resolvedBid.isEmpty()) {
                JSONObject client = new JSONObject();
                client.put("clientName", "WEB_REMIX");
                client.put("clientVersion", "1.20250115.01.00");
                client.put("hl", "en");
                client.put("gl", "ID");

                JSONObject req = new JSONObject();
                req.put("context", new JSONObject().put("client", client));
                req.put("browseId", resolvedBid);

                String raw = httpPostJson(
                    "https://music.youtube.com/youtubei/v1/browse?prettyPrint=false",
                    req.toString(), 5000, 12000, YTM_WEB_UA, null, null, null, null
                );
                JSONObject root = new JSONObject(raw);

                // Extract high-res artist header avatar/name if present
                JSONObject hdr = root.optJSONObject("header");
                if (hdr != null) {
                    JSONObject ih = hdr.optJSONObject("musicImmersiveHeaderRenderer");
                    if (ih == null) ih = hdr.optJSONObject("musicVisualHeaderRenderer");
                    if (ih != null) {
                        String t = extractSimpleRuns(ih.optJSONObject("title"));
                        if (!t.isEmpty()) cleanName = t;
                        String th = extractThumbUrl(ih.optJSONObject("thumbnail"), 480);
                        if (!th.isEmpty()) avatar = th;
                    }
                }

                walkArtistBrowse(root, songs, seenTrackIds, albums, seenAlbumIds, cleanName);
            }

            // Supplement with targeted artist songs search so user gets a rich discography list (15-20 songs)
            if (!cleanName.isEmpty() && songs.length() < 15) {
                JSONArray extra = scrapeYouTubeMusicSearch(cleanName, "Artist", 20);
                String lowerArtist = cleanName.toLowerCase();
                for (int i = 0; i < extra.length() && songs.length() < 25; i++) {
                    JSONObject t = extra.optJSONObject(i);
                    if (t == null) continue;
                    String ta = t.optString("artist", "").toLowerCase();
                    if (ta.contains(lowerArtist) || lowerArtist.contains(ta)) {
                        String id = t.optString("id", "");
                        if (!id.isEmpty() && seenTrackIds.add(id)) songs.put(t);
                    }
                }
            }

            if (songs.length() > 0 && ctx != null) {
                SupabaseMusicRepo.get(ctx).upsertTracksFromJsonArray(songs);
            }
            if (avatar.isEmpty() && songs.length() > 0) {
                avatar = songs.optJSONObject(0).optString("thumbnailUrl", "");
            }

            profile.put("browseId", resolvedBid);
            profile.put("name", cleanName.isEmpty() ? "Artis" : cleanName);
            profile.put("subtitle", subtitle);
            profile.put("thumbnailUrl", avatar);
            profile.put("albums", albums);
            profile.put("tracks", songs);
        } catch (Throwable ignored) {}
        return profile;
    }

    private static void walkArtistBrowse(
        Object node,
        JSONArray songs, Set<String> seenSongs,
        JSONArray albums, Set<String> seenAlbums,
        String artistName
    ) {
        if (node == null) return;
        if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length(); i++) {
                walkArtistBrowse(arr.opt(i), songs, seenSongs, albums, seenAlbums, artistName);
            }
            return;
        }
        if (!(node instanceof JSONObject)) return;
        JSONObject obj = (JSONObject) node;

        JSONObject listR = obj.optJSONObject("musicResponsiveListItemRenderer");
        if (listR != null && songs.length() < 25) {
            JSONObject parsed = parseYtmRenderer(listR, "Artist", songs.length());
            if (parsed != null) {
                try {
                    if ("Unknown Artist".equals(parsed.optString("artist")) && !artistName.isEmpty()) {
                        parsed.put("artist", artistName);
                    }
                } catch (Throwable ignored) {}
                String id = parsed.optString("id", "");
                if (!id.isEmpty() && seenSongs.add(id)) songs.put(parsed);
            }
        }

        JSONObject twoRow = obj.optJSONObject("musicTwoRowItemRenderer");
        if (twoRow != null && albums.length() < 16) {
            try {
                JSONObject nav = twoRow.optJSONObject("navigationEndpoint");
                JSONObject be = nav != null ? nav.optJSONObject("browseEndpoint") : null;
                String bid = be != null ? be.optString("browseId", "") : "";
                if (bid.startsWith("MPREb_") && seenAlbums.add(bid)) {
                    String title = extractSimpleRuns(twoRow.optJSONObject("title"));
                    String sub = extractSimpleRuns(twoRow.optJSONObject("subtitle")).replace("•", "·");
                    String cover = extractThumbUrl(twoRow.optJSONObject("thumbnailRenderer"), 360);
                    if (!title.isEmpty()) {
                        JSONObject alb = new JSONObject();
                        alb.put("browseId", bid);
                        alb.put("title", title);
                        alb.put("subtitle", sub);
                        alb.put("artist", artistName);
                        alb.put("coverUrl", cover);
                        albums.put(alb);
                    }
                }
            } catch (Throwable ignored) {}
        }

        Iterator<String> keys = obj.keys();
        while (keys.hasNext()) {
            Object child = obj.opt(keys.next());
            if (child instanceof JSONObject || child instanceof JSONArray) {
                walkArtistBrowse(child, songs, seenSongs, albums, seenAlbums, artistName);
            }
        }
    }

    /**
     * Fetches full ordered tracklist for a YouTube Music Album (browseId MPREb_...).
     */
    public static JSONObject fetchAlbumDetail(Context ctx, String browseId, String albumTitle, String artistFallback, String coverFallback) {
        JSONObject out = new JSONObject();
        JSONArray tracks = new JSONArray();
        try {
            String title = albumTitle != null ? albumTitle : "Album";
            String artist = artistFallback != null ? artistFallback : "Unknown Artist";
            String cover = coverFallback != null ? coverFallback : "";
            int albumYear = 0;

            JSONObject client = new JSONObject();
            client.put("clientName", "WEB_REMIX");
            client.put("clientVersion", "1.20250115.01.00");
            client.put("hl", "en");
            client.put("gl", "ID");

            JSONObject req = new JSONObject();
            req.put("context", new JSONObject().put("client", client));
            req.put("browseId", browseId);

            String raw = httpPostJson(
                "https://music.youtube.com/youtubei/v1/browse?prettyPrint=false",
                req.toString(), 5000, 12000, YTM_WEB_UA, null, null, null, null
            );
            JSONObject root = new JSONObject(raw);

            Set<String> seen = new HashSet<>();
            walkYtmItems(root, tracks, seen, "Album", 50);

            // Patch missing artist / cover / album metadata on album tracks
            for (int i = 0; i < tracks.length(); i++) {
                JSONObject tr = tracks.optJSONObject(i);
                if (tr == null) continue;
                if ("Unknown Artist".equals(tr.optString("artist")) || tr.optString("artist").isEmpty()) {
                    tr.put("artist", artist);
                }
                if (tr.optString("album").isEmpty()) tr.put("album", title);
                if (!cover.isEmpty() && (tr.optString("thumbnailUrl").isEmpty() || tr.optString("thumbnailUrl").contains("hqdefault"))) {
                    tr.put("thumbnailUrl", cover);
                }
                if (albumYear > 0 && tr.optInt("releaseYear", 0) == 0) tr.put("releaseYear", albumYear);
            }

            if (tracks.length() > 0 && ctx != null) {
                SupabaseMusicRepo.get(ctx).upsertTracksFromJsonArray(tracks);
            }

            out.put("browseId", browseId);
            out.put("title", title);
            out.put("artist", artist);
            out.put("coverUrl", cover);
            out.put("tracks", tracks);
        } catch (Throwable ignored) {}
        return out;
    }

    private static String extractSimpleRuns(JSONObject obj) {
        if (obj == null) return "";
        JSONArray runs = obj.optJSONArray("runs");
        if (runs == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject r = runs.optJSONObject(i);
            if (r != null) sb.append(r.optString("text", ""));
        }
        return sb.toString().trim();
    }

    private static String extractThumbUrl(JSONObject thObj, int targetSize) {
        if (thObj == null) return "";
        JSONObject mtr = thObj.optJSONObject("musicThumbnailRenderer");
        JSONObject th2 = mtr != null ? mtr.optJSONObject("thumbnail") : thObj.optJSONObject("thumbnail");
        JSONArray thumbs = th2 != null ? th2.optJSONArray("thumbnails") : null;
        if (thumbs != null && thumbs.length() > 0) {
            JSONObject last = thumbs.optJSONObject(thumbs.length() - 1);
            String u = last != null ? last.optString("url", "") : "";
            if (!u.isEmpty()) {
                return u.replaceAll("=w\\d+-h\\d+.*", "=w" + targetSize + "-h" + targetSize + "-l90-rj");
            }
        }
        return "";
    }

    /**
     * Smart Shuffle AI discovery refill: feeds Supabase catalog + live YouTube Music tracks matched to
     * the currently playing track's genre/vibe & artist into Rust's smart_pool so the 10-track batch
     * stays cohesive and personalized!
     */
    public static int refillSmartShuffleTracks(Context ctx, String seedTitle, String seedArtist, String mood) {
        syncTasteProfile(ctx, false);
        int added = 0;
        try {
            String supa = SupabaseMusicRepo.get(ctx).queryTracksJson("all", null);
            if (supa != null && supa.length() > 4) {
                added += RustBridge.feedSmartPoolJson(supa);
            }
        } catch (Throwable ignored) {}
        try {
            String cleanMood = (mood != null && !mood.trim().isEmpty()
                && !"Trending".equalsIgnoreCase(mood) && !"Untuk Kamu".equalsIgnoreCase(mood)
                && !"Artist".equalsIgnoreCase(mood) && !"Album".equalsIgnoreCase(mood))
                ? mood.trim() : "";
            String cleanArtist = (seedArtist != null && !seedArtist.trim().isEmpty()
                && !"Unknown Artist".equals(seedArtist) && !"Pilih lagu untuk mulai".equals(seedArtist))
                ? seedArtist.trim() : "";

            String q;
            if (!cleanMood.isEmpty() && !cleanArtist.isEmpty()) {
                q = cleanMood + " " + cleanArtist + " mix";
            } else if (!cleanArtist.isEmpty()) {
                q = cleanArtist + " similar songs";
            } else if (!cleanMood.isEmpty()) {
                q = moodToQuery(cleanMood);
            } else {
                q = moodToQuery("Trending");
            }
            JSONArray ytm = scrapeYouTubeMusicSearch(q, cleanMood, 18);
            if (ytm.length() > 0) {
                SupabaseMusicRepo.get(ctx).upsertTracksFromJsonArray(ytm);
                added += RustBridge.feedSmartPoolJson(ytm.toString());
            }
        } catch (Throwable ignored) {}
        return added;
    }

    /**
     * Background Autoplay refill using real YouTube Music related query + Supabase catalog.
     */
    public static int refillAutoplayStandalone(Context ctx, String seedTitle, String seedArtist, String mood) {
        try {
            String q = (seedArtist != null && !seedArtist.isEmpty() && !"Unknown Artist".equals(seedArtist))
                ? (seedArtist + " songs")
                : moodToQuery(mood);
            JSONArray ytm = scrapeYouTubeMusicSearch(q, mood, 12);
            if (ytm.length() > 0) {
                SupabaseMusicRepo.get(ctx).upsertTracksFromJsonArray(ytm);
                return RustBridge.appendAutoplayJson(ytm.toString(), false, "");
            }
        } catch (Throwable ignored) {}
        String supa = SupabaseMusicRepo.get(ctx).queryTracksJson("all", null);
        return RustBridge.appendAutoplayJson(supa, false, "");
    }

    /**
     * Fetches synced LRC lyrics directly from lrclib.net and caches in shared Supabase music.lyrics_cache.
     */
    public static String fetchLyricsStandalone(Context ctx, String trackId, String title, String artist) {
        SupabaseMusicRepo db = SupabaseMusicRepo.get(ctx);
        String[] cached = db.getCachedLyrics(trackId);
        if (cached != null && (!cached[0].isEmpty() || !cached[1].isEmpty())) {
            return RustBridge.ingestLyrics(cached[0], cached[1]);
        }

        String synced = "";
        String plain = "";
        try {
            String q = ((title != null ? title : "") + " " + (artist != null ? artist : "")).trim();
            String raw = httpGet("https://lrclib.net/api/search?q=" + enc(q), 4000, 8000, null);
            JSONArray list = new JSONArray(raw);
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) continue;
                String s = item.optString("syncedLyrics", "");
                String p = item.optString("plainLyrics", "");
                if (!s.isEmpty()) { synced = s; plain = p; break; }
                if (plain.isEmpty() && !p.isEmpty()) plain = p;
            }
            if (!synced.isEmpty() || !plain.isEmpty()) {
                db.saveLyrics(trackId, synced, plain);
            }
        } catch (Throwable ignored) {}
        return RustBridge.ingestLyrics(synced, plain);
    }

    private static void appendUnique(JSONArray dst, JSONArray src, Set<String> seen, String pcBase) {
        if (src == null) return;
        for (int i = 0; i < src.length(); i++) {
            JSONObject t = src.optJSONObject(i);
            if (t == null) continue;
            String id = t.optString("id", "");
            if (id.isEmpty() || !seen.add(id)) continue;
            try {
                if (!pcBase.isEmpty() && t.optString("streamUrl", "").isEmpty()) {
                    t.put("streamUrl", pcBase + "/api/stream/" + enc(id));
                }
                dst.put(t);
            } catch (Throwable ignored) {}
        }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s != null ? s : "", "UTF-8"); }
        catch (Throwable t) { return ""; }
    }

    public static final class FetchResult {
        public final String json;
        public final String modeLabel;
        public FetchResult(String json, String modeLabel) {
            this.json = json;
            this.modeLabel = modeLabel;
        }
    }
}
