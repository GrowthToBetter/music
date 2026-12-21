package id.lokalfm.app;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Unified Supabase PostgreSQL repository (schema: music) with Multi-User Auth + Session Cache:
 * - Isolates playlists (music.playlists.owner_id), likes, play counts, & taste history
 *   (music.user_track_state) per logged-in user so accounts never mix!
 * - Caches auth session locally in SharedPreferences("lokalfm_auth") for instant auto-login
 * - ZERO SQLite database on Android
 */
public final class SupabaseMusicRepo {
    private static final String PREF_AUTH = "lokalfm_auth";
    private static volatile SupabaseMusicRepo instance;

    private final Context appCtx;
    private final SupabasePgClient pg;
    private volatile String lastError = "";
    private volatile boolean schemaEnsured = false;

    // Cached Auth Session State
    private volatile String activeUserId = "default";
    private volatile String activeUsername = "";
    private volatile String activeDisplayName = "Tamu";
    private volatile String activeSessionToken = "";

    public static SupabaseMusicRepo get(Context ctx) {
        if (instance == null) {
            synchronized (SupabaseMusicRepo.class) {
                if (instance == null) {
                    Context app = ctx.getApplicationContext();
                    try { app.deleteDatabase("lokalfm_device.db"); } catch (Throwable ignored) {}
                    SharedPreferences prefs = app.getSharedPreferences("lokalfm_rust", Context.MODE_PRIVATE);
                    String url = prefs.getString("database_url", BuildSecrets.SUPABASE_DATABASE_URL);
                    if (url == null || url.trim().isEmpty()) url = BuildSecrets.SUPABASE_DATABASE_URL;
                    instance = new SupabaseMusicRepo(app, url);
                }
            }
        }
        return instance;
    }

    private SupabaseMusicRepo(Context app, String databaseUrl) {
        this.appCtx = app;
        this.pg = new SupabasePgClient(databaseUrl);
        loadCachedAuth();
    }

    private void loadCachedAuth() {
        SharedPreferences ap = appCtx.getSharedPreferences(PREF_AUTH, Context.MODE_PRIVATE);
        String uid = ap.getString("user_id", "");
        String uname = ap.getString("username", "");
        String dname = ap.getString("display_name", "");
        String tok = ap.getString("session_token", "");
        if (!uid.isEmpty() && !tok.isEmpty()) {
            activeUserId = uid;
            activeUsername = uname;
            activeDisplayName = dname.isEmpty() ? uname : dname;
            activeSessionToken = tok;
        } else {
            activeUserId = "default";
            activeUsername = "";
            activeDisplayName = "Tamu";
            activeSessionToken = "";
        }
    }

    private void persistAuth(String uid, String uname, String dname, String tok) {
        activeUserId = uid;
        activeUsername = uname;
        activeDisplayName = dname;
        activeSessionToken = tok;
        appCtx.getSharedPreferences(PREF_AUTH, Context.MODE_PRIVATE).edit()
            .putString("user_id", uid)
            .putString("username", uname)
            .putString("display_name", dname)
            .putString("session_token", tok)
            .apply();
    }

    public boolean isLoggedIn() {
        return activeUserId != null && !"default".equals(activeUserId) && !activeSessionToken.isEmpty();
    }

    public String getActiveUserId() { return activeUserId; }
    public String getActiveUsername() { return activeUsername; }
    public String getActiveDisplayName() { return activeDisplayName; }

    public void logout() {
        String uid = activeUserId;
        persistAuth("default", "", "Tamu", "");
        if (uid != null && !"default".equals(uid) && pg.isConfigured()) {
            try {
                pg.exec("UPDATE music.users SET session_token = '' WHERE id = " + SupabasePgClient.sqlLit(uid));
            } catch (Throwable ignored) {}
        }
    }

    public void reconfigure(String databaseUrl) {
        this.lastError = "";
        this.schemaEnsured = false;
        pg.configure(databaseUrl);
    }

    public boolean isConfigured() { return pg.isConfigured(); }
    public String getLastError() { return lastError; }

    public synchronized void ensureUserTables() {
        if (schemaEnsured || !pg.isConfigured()) return;
        try {
            pg.exec(
                "CREATE TABLE IF NOT EXISTS music.users (" +
                "id TEXT PRIMARY KEY, username TEXT UNIQUE NOT NULL, display_name TEXT NOT NULL, " +
                "password_hash TEXT NOT NULL, session_token TEXT DEFAULT '', created_at BIGINT NOT NULL)"
            );
            pg.exec(
                "CREATE TABLE IF NOT EXISTS music.user_track_state (" +
                "user_id TEXT NOT NULL, track_id TEXT NOT NULL REFERENCES music.tracks(id) ON DELETE CASCADE, " +
                "is_liked BOOLEAN DEFAULT FALSE, play_count INTEGER DEFAULT 0, last_played_at BIGINT DEFAULT 0, " +
                "PRIMARY KEY (user_id, track_id))"
            );
            pg.exec("ALTER TABLE music.playlists ADD COLUMN IF NOT EXISTS owner_id TEXT DEFAULT 'default'");
            pg.exec("CREATE INDEX IF NOT EXISTS idx_music_playlists_owner ON music.playlists(owner_id, updated_at DESC)");
            pg.exec("CREATE INDEX IF NOT EXISTS idx_music_uts_user_liked ON music.user_track_state(user_id, last_played_at DESC) WHERE is_liked = TRUE");
            pg.exec("CREATE INDEX IF NOT EXISTS idx_music_uts_user_recent ON music.user_track_state(user_id, last_played_at DESC) WHERE last_played_at > 0");
            schemaEnsured = true;
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    public AuthResult verifyCachedSession() {
        if (!isLoggedIn()) return AuthResult.ok(activeUserId, activeUsername, activeDisplayName);
        if (!pg.isConfigured()) return AuthResult.ok(activeUserId, activeUsername, activeDisplayName);
        ensureUserTables();
        try {
            List<Map<String, String>> rows = pg.query(
                "SELECT id, username, display_name FROM music.users WHERE id = " +
                SupabasePgClient.sqlLit(activeUserId) + " AND session_token = " +
                SupabasePgClient.sqlLit(activeSessionToken) + " LIMIT 1"
            );
            if (!rows.isEmpty()) {
                Map<String, String> r = rows.get(0);
                persistAuth(nonNull(r.get("id")), nonNull(r.get("username")), nonNull(r.get("display_name")), activeSessionToken);
                return AuthResult.ok(activeUserId, activeUsername, activeDisplayName);
            } else {
                // Token expired/invalidated remotely
                persistAuth("default", "", "Tamu", "");
                return AuthResult.fail("Sesi berakhir, silakan masuk kembali.");
            }
        } catch (Throwable ignored) {
            // Keep cached auth on transient network glitch
            return AuthResult.ok(activeUserId, activeUsername, activeDisplayName);
        }
    }

    public AuthResult registerUser(String rawUsername, String password, String displayName) {
        String uname = rawUsername != null ? rawUsername.trim().toLowerCase() : "";
        if (uname.length() < 3 || !uname.matches("[a-z0-9._-]+")) {
            return AuthResult.fail("Username minimal 3 karakter (huruf, angka, titik, _ atau -).");
        }
        if (password == null || password.length() < 4) {
            return AuthResult.fail("Password minimal 4 karakter.");
        }
        String dname = (displayName != null && !displayName.trim().isEmpty()) ? displayName.trim() : uname;
        ensureUserTables();
        try {
            List<Map<String, String>> exists = pg.query(
                "SELECT id FROM music.users WHERE lower(username) = " + SupabasePgClient.sqlLit(uname) + " LIMIT 1"
            );
            if (!exists.isEmpty()) {
                return AuthResult.fail("Username \"" + uname + "\" sudah terdaftar.");
            }
            long now = System.currentTimeMillis();
            String uid = "u_" + now + "_" + randomHex(4);
            String passHash = hashPassword(password);
            String token = randomHex(24);
            pg.exec(
                "INSERT INTO music.users (id, username, display_name, password_hash, session_token, created_at) VALUES (" +
                SupabasePgClient.sqlLit(uid) + "," +
                SupabasePgClient.sqlLit(uname) + "," +
                SupabasePgClient.sqlLit(dname) + "," +
                SupabasePgClient.sqlLit(passHash) + "," +
                SupabasePgClient.sqlLit(token) + "," + now + ")"
            );
            persistAuth(uid, uname, dname, token);
            lastError = "";
            return AuthResult.ok(uid, uname, dname);
        } catch (Throwable e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.toString();
            lastError = msg;
            return AuthResult.fail("Gagal mendaftar: " + msg);
        }
    }

    public AuthResult loginUser(String rawUsername, String password) {
        String uname = rawUsername != null ? rawUsername.trim().toLowerCase() : "";
        if (uname.isEmpty() || password == null || password.isEmpty()) {
            return AuthResult.fail("Username dan password wajib diisi.");
        }
        ensureUserTables();
        try {
            List<Map<String, String>> rows = pg.query(
                "SELECT id, username, display_name, password_hash FROM music.users WHERE lower(username) = " +
                SupabasePgClient.sqlLit(uname) + " LIMIT 1"
            );
            if (rows.isEmpty()) {
                return AuthResult.fail("Akun tidak ditemukan.");
            }
            Map<String, String> r = rows.get(0);
            String storedHash = nonNull(r.get("password_hash"));
            if (!verifyPassword(password, storedHash)) {
                return AuthResult.fail("Password salah.");
            }
            String uid = nonNull(r.get("id"));
            String dname = nonNull(r.get("display_name"));
            String token = randomHex(24);
            pg.exec("UPDATE music.users SET session_token = " + SupabasePgClient.sqlLit(token) +
                " WHERE id = " + SupabasePgClient.sqlLit(uid));
            persistAuth(uid, uname, dname, token);
            lastError = "";
            return AuthResult.ok(uid, uname, dname);
        } catch (Throwable e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.toString();
            lastError = msg;
            return AuthResult.fail("Gagal masuk: " + msg);
        }
    }

    public void upsertTracksFromJsonArray(JSONArray arr) {
        if (arr == null || arr.length() == 0 || !pg.isConfigured()) return;
        long now = System.currentTimeMillis();
        StringBuilder values = new StringBuilder(arr.length() * 140);
        int count = 0;

        for (int i = 0; i < arr.length(); i++) {
            JSONObject t = arr.optJSONObject(i);
            if (t == null) continue;
            String id = t.optString("id", "").trim();
            String title = t.optString("title", "").trim();
            String source = t.optString("source", "youtube").trim();
            if (id.isEmpty() || title.isEmpty() || "local".equals(source)) continue;

            if (count > 0) values.append(',');
            String videoId = t.optString("videoId", "");
            String streamUrl = t.optString("streamUrl", "");
            String artist = t.optString("artist", "Unknown Artist");
            String album = t.optString("album", "");
            int durationSec = Math.max(0, t.optInt("durationSec", 0));
            String thumb = t.optString("thumbnailUrl", "");
            String mood = t.optString("mood", "");
            int releaseYear = Math.max(0, t.optInt("releaseYear", 0));
            long trendScore = Math.max(0L, t.optLong("trendScore", 0L));

            values.append('(')
                .append(SupabasePgClient.sqlLit(id)).append(',')
                .append(SupabasePgClient.sqlLit(source)).append(',')
                .append(videoId.isEmpty() ? "NULL" : SupabasePgClient.sqlLit(videoId)).append(',')
                .append(SupabasePgClient.sqlLit(streamUrl)).append(',')
                .append(SupabasePgClient.sqlLit(title)).append(',')
                .append(SupabasePgClient.sqlLit(artist)).append(',')
                .append(SupabasePgClient.sqlLit(album)).append(',')
                .append(durationSec).append(',')
                .append(SupabasePgClient.sqlLit(thumb)).append(',')
                .append(SupabasePgClient.sqlLit(mood)).append(',')
                .append(releaseYear).append(',')
                .append(trendScore).append(',')
                .append(now)
                .append(')');
            count++;
            if (count >= 60) break;
        }
        if (count == 0) return;

        String sql = "INSERT INTO music.tracks " +
            "(id, source, video_id, stream_url, title, artist, album, duration_sec, thumbnail_url, mood, release_year, trend_score, created_at) " +
            "VALUES " + values + " " +
            "ON CONFLICT (id) DO UPDATE SET " +
            "title = EXCLUDED.title, artist = EXCLUDED.artist, " +
            "album = CASE WHEN EXCLUDED.album <> '' THEN EXCLUDED.album ELSE music.tracks.album END, " +
            "duration_sec = CASE WHEN EXCLUDED.duration_sec > 0 THEN EXCLUDED.duration_sec ELSE music.tracks.duration_sec END, " +
            "thumbnail_url = CASE WHEN EXCLUDED.thumbnail_url <> '' THEN EXCLUDED.thumbnail_url ELSE music.tracks.thumbnail_url END, " +
            "mood = CASE WHEN EXCLUDED.mood <> '' THEN EXCLUDED.mood ELSE music.tracks.mood END, " +
            "release_year = CASE WHEN EXCLUDED.release_year > 0 THEN EXCLUDED.release_year ELSE music.tracks.release_year END, " +
            "trend_score = GREATEST(COALESCE(music.tracks.trend_score, 0), EXCLUDED.trend_score), " +
            "stream_url = CASE WHEN EXCLUDED.stream_url <> '' THEN EXCLUDED.stream_url ELSE COALESCE(music.tracks.stream_url, '') END";
        try {
            pg.exec(sql);
            lastError = "";
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    public boolean toggleLike(String trackId) {
        if (trackId == null || trackId.isEmpty() || !pg.isConfigured()) return false;
        ensureUserTables();
        try {
            if (isLoggedIn()) {
                List<Map<String, String>> rows = pg.query(
                    "INSERT INTO music.user_track_state (user_id, track_id, is_liked, play_count, last_played_at) " +
                    "VALUES (" + SupabasePgClient.sqlLit(activeUserId) + "," + SupabasePgClient.sqlLit(trackId) + ",TRUE,0," + System.currentTimeMillis() + ") " +
                    "ON CONFLICT (user_id, track_id) DO UPDATE SET is_liked = NOT COALESCE(music.user_track_state.is_liked, FALSE) " +
                    "RETURNING is_liked"
                );
                lastError = "";
                return !rows.isEmpty() && "t".equalsIgnoreCase(rows.get(0).get("is_liked"));
            } else {
                List<Map<String, String>> rows = pg.query(
                    "UPDATE music.tracks SET is_liked = NOT COALESCE(is_liked, FALSE) " +
                    "WHERE id = " + SupabasePgClient.sqlLit(trackId) + " RETURNING is_liked"
                );
                lastError = "";
                return !rows.isEmpty() && "t".equalsIgnoreCase(rows.get(0).get("is_liked"));
            }
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
            return false;
        }
    }

    public void recordPlay(String trackId) {
        if (trackId == null || trackId.isEmpty() || trackId.startsWith("local:") || !pg.isConfigured()) return;
        ensureUserTables();
        long now = System.currentTimeMillis();
        try {
            if (isLoggedIn()) {
                pg.exec(
                    "INSERT INTO music.user_track_state (user_id, track_id, is_liked, play_count, last_played_at) " +
                    "VALUES (" + SupabasePgClient.sqlLit(activeUserId) + "," + SupabasePgClient.sqlLit(trackId) + ",FALSE,1," + now + ") " +
                    "ON CONFLICT (user_id, track_id) DO UPDATE SET play_count = COALESCE(music.user_track_state.play_count, 0) + 1, last_played_at = " + now
                );
            } else {
                pg.exec("UPDATE music.tracks SET play_count = COALESCE(play_count, 0) + 1, last_played_at = " + now +
                    " WHERE id = " + SupabasePgClient.sqlLit(trackId));
            }
            lastError = "";
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    public String queryUserTasteHistoryJson() {
        if (!pg.isConfigured()) return "[]";
        ensureUserTables();
        String sql;
        if (isLoggedIn()) {
            sql = "SELECT t.id, t.title, t.artist, COALESCE(t.mood,'') AS mood, COALESCE(t.release_year,0) AS release_year, " +
                "COALESCE(u.is_liked,FALSE) AS is_liked, COALESCE(u.play_count,0) AS play_count, COALESCE(u.last_played_at,0) AS last_played_at " +
                "FROM music.user_track_state u INNER JOIN music.tracks t ON t.id = u.track_id " +
                "WHERE u.user_id = " + SupabasePgClient.sqlLit(activeUserId) + " AND t.source <> 'local' " +
                "AND (u.is_liked = TRUE OR u.play_count > 0) ORDER BY u.last_played_at DESC, u.play_count DESC LIMIT 150";
        } else {
            sql = "SELECT id, title, artist, COALESCE(mood,'') AS mood, COALESCE(release_year,0) AS release_year, " +
                "COALESCE(is_liked,FALSE) AS is_liked, COALESCE(play_count,0) AS play_count, COALESCE(last_played_at,0) AS last_played_at " +
                "FROM music.tracks WHERE source <> 'local' AND (is_liked = TRUE OR play_count > 0) " +
                "ORDER BY last_played_at DESC, play_count DESC LIMIT 150";
        }
        try {
            List<Map<String, String>> rows = pg.query(sql);
            JSONArray arr = new JSONArray();
            for (Map<String, String> r : rows) {
                JSONObject o = new JSONObject();
                o.put("id", nonNull(r.get("id")));
                o.put("title", nonNull(r.get("title")));
                o.put("artist", nonNull(r.get("artist")));
                o.put("mood", nonNull(r.get("mood")));
                o.put("releaseYear", parseIntSafe(r.get("release_year")));
                o.put("isLiked", "t".equalsIgnoreCase(r.get("is_liked")));
                o.put("playCount", parseIntSafe(r.get("play_count")));
                o.put("lastPlayedAt", parseLongSafe(r.get("last_played_at")));
                arr.put(o);
            }
            lastError = "";
            return arr.toString();
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
            return "[]";
        }
    }

    public String queryTracksJson(String filter, String searchQuery) {
        if (!pg.isConfigured()) return "[]";
        ensureUserTables();
        String sql;
        if (isLoggedIn()) {
            String uLit = SupabasePgClient.sqlLit(activeUserId);
            String cols = "t.id, t.source, COALESCE(t.video_id,'') AS video_id, COALESCE(t.stream_url,'') AS stream_url, " +
                "t.title, t.artist, COALESCE(t.album,'') AS album, COALESCE(t.duration_sec,0) AS duration_sec, " +
                "COALESCE(t.thumbnail_url,'') AS thumbnail_url, COALESCE(t.mood,'') AS mood, " +
                "COALESCE(t.release_year,0) AS release_year, COALESCE(t.trend_score,0) AS trend_score, " +
                "COALESCE(u.is_liked,FALSE) AS is_liked, COALESCE(u.play_count,0) AS play_count";
            String join = "FROM music.tracks t LEFT JOIN music.user_track_state u ON u.track_id = t.id AND u.user_id = " + uLit + " ";
            if (searchQuery != null && !searchQuery.trim().isEmpty()) {
                String pat = SupabasePgClient.sqlLit("%" + searchQuery.trim().toLowerCase() + "%");
                sql = "SELECT " + cols + " " + join +
                    "WHERE t.source <> 'local' AND lower(coalesce(t.title,'') || ' ' || coalesce(t.artist,'') || ' ' || coalesce(t.album,'')) LIKE " + pat +
                    " ORDER BY t.trend_score DESC LIMIT 60";
            } else if ("liked".equals(filter)) {
                sql = "SELECT " + cols + " " + join + "WHERE t.source <> 'local' AND u.is_liked = TRUE ORDER BY u.last_played_at DESC LIMIT 120";
            } else if ("recent".equals(filter)) {
                sql = "SELECT " + cols + " " + join + "WHERE t.source <> 'local' AND u.last_played_at > 0 ORDER BY u.last_played_at DESC LIMIT 60";
            } else {
                sql = "SELECT " + cols + " " + join + "WHERE t.source <> 'local' ORDER BY t.trend_score DESC, COALESCE(u.play_count,0) DESC LIMIT 120";
            }
        } else {
            String baseCols = "id, source, COALESCE(video_id,'') AS video_id, COALESCE(stream_url,'') AS stream_url, " +
                "title, artist, COALESCE(album,'') AS album, COALESCE(duration_sec,0) AS duration_sec, " +
                "COALESCE(thumbnail_url,'') AS thumbnail_url, COALESCE(mood,'') AS mood, " +
                "COALESCE(release_year,0) AS release_year, COALESCE(trend_score,0) AS trend_score, " +
                "COALESCE(is_liked,FALSE) AS is_liked, COALESCE(play_count,0) AS play_count";
            if (searchQuery != null && !searchQuery.trim().isEmpty()) {
                String pat = SupabasePgClient.sqlLit("%" + searchQuery.trim().toLowerCase() + "%");
                sql = "SELECT " + baseCols + " FROM music.tracks " +
                    "WHERE source <> 'local' AND lower(coalesce(title,'') || ' ' || coalesce(artist,'') || ' ' || coalesce(album,'')) LIKE " + pat +
                    " ORDER BY trend_score DESC, play_count DESC LIMIT 60";
            } else if ("liked".equals(filter)) {
                sql = "SELECT " + baseCols + " FROM music.tracks WHERE source <> 'local' AND is_liked = TRUE ORDER BY created_at DESC LIMIT 120";
            } else if ("recent".equals(filter)) {
                sql = "SELECT " + baseCols + " FROM music.tracks WHERE source <> 'local' AND last_played_at > 0 ORDER BY last_played_at DESC LIMIT 60";
            } else {
                sql = "SELECT " + baseCols + " FROM music.tracks WHERE source <> 'local' ORDER BY trend_score DESC, play_count DESC, release_year DESC LIMIT 120";
            }
        }

        try {
            List<Map<String, String>> rows = pg.query(sql);
            lastError = "";
            return rowsToTracksJsonArray(rows).toString();
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
            return "[]";
        }
    }

    public String[] getCachedLyrics(String trackId) {
        if (trackId == null || trackId.isEmpty() || !pg.isConfigured()) return null;
        try {
            List<Map<String, String>> rows = pg.query(
                "SELECT COALESCE(synced_lrc,'') AS synced_lrc, COALESCE(plain_lyrics,'') AS plain_lyrics " +
                "FROM music.lyrics_cache WHERE track_id = " + SupabasePgClient.sqlLit(trackId) + " LIMIT 1"
            );
            lastError = "";
            if (!rows.isEmpty()) return new String[]{rows.get(0).get("synced_lrc"), rows.get(0).get("plain_lyrics")};
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
        }
        return null;
    }

    public void saveLyrics(String trackId, String synced, String plain) {
        if (trackId == null || trackId.isEmpty() || !pg.isConfigured()) return;
        try {
            pg.exec(
                "INSERT INTO music.lyrics_cache (track_id, synced_lrc, plain_lyrics, source, fetched_at) VALUES (" +
                SupabasePgClient.sqlLit(trackId) + "," +
                SupabasePgClient.sqlLit(synced != null ? synced : "") + "," +
                SupabasePgClient.sqlLit(plain != null ? plain : "") + "," +
                "'lrclib'," + System.currentTimeMillis() + ") " +
                "ON CONFLICT (track_id) DO UPDATE SET synced_lrc = EXCLUDED.synced_lrc, plain_lyrics = EXCLUDED.plain_lyrics, fetched_at = EXCLUDED.fetched_at"
            );
            lastError = "";
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    public String createPlaylist(String name) {
        if (!pg.isConfigured()) return "";
        ensureUserTables();
        String clean = (name == null || name.trim().isEmpty()) ? "Playlist Baru" : name.trim();
        long now = System.currentTimeMillis();
        String id = "pl_" + now + "_" + randomHex(3);
        try {
            pg.exec(
                "INSERT INTO music.playlists (id, name, description, mood, is_system, owner_id, created_at, updated_at) VALUES (" +
                SupabasePgClient.sqlLit(id) + "," +
                SupabasePgClient.sqlLit(clean) + ",'','',FALSE," +
                SupabasePgClient.sqlLit(activeUserId) + "," + now + "," + now + ")"
            );
            lastError = "";
            return id;
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
            return "";
        }
    }

    public void addTrackToPlaylist(String playlistId, String trackId) {
        if (playlistId == null || playlistId.isEmpty() || trackId == null || trackId.isEmpty() || !pg.isConfigured()) return;
        long now = System.currentTimeMillis();
        try {
            pg.exec(
                "INSERT INTO music.playlist_tracks (playlist_id, track_id, position, added_at) " +
                "VALUES (" + SupabasePgClient.sqlLit(playlistId) + "," + SupabasePgClient.sqlLit(trackId) + "," +
                "COALESCE((SELECT MAX(position) + 1 FROM music.playlist_tracks WHERE playlist_id = " + SupabasePgClient.sqlLit(playlistId) + "), 0)," +
                now + ") ON CONFLICT (playlist_id, track_id) DO NOTHING"
            );
            pg.exec("UPDATE music.playlists SET updated_at = " + now + " WHERE id = " + SupabasePgClient.sqlLit(playlistId));
            lastError = "";
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    public boolean deletePlaylist(String playlistId) {
        if (playlistId == null || playlistId.trim().isEmpty() || !pg.isConfigured()) return false;
        ensureUserTables();
        String pidLit = SupabasePgClient.sqlLit(playlistId.trim());
        String ownerCond = isLoggedIn()
            ? ("owner_id = " + SupabasePgClient.sqlLit(activeUserId))
            : "COALESCE(owner_id, 'default') = 'default'";
        try {
            // Verify ownership & non-system before deleting child tracks + playlist row
            List<Map<String, String>> deleted = pg.query(
                "DELETE FROM music.playlists WHERE id = " + pidLit +
                " AND " + ownerCond + " AND COALESCE(is_system, FALSE) = FALSE RETURNING id"
            );
            if (deleted.isEmpty()) {
                lastError = "Playlist bawaan atau milik akun lain tidak dapat dihapus";
                return false;
            }
            // Defensive cleanup in case foreign key cascade is absent on older schemas
            try {
                pg.exec("DELETE FROM music.playlist_tracks WHERE playlist_id = " + pidLit);
            } catch (Throwable ignored) {}
            try {
                OfflineManager.get(appCtx).removePlaylistOffline(playlistId.trim());
            } catch (Throwable ignored) {}
            lastError = "";
            return true;
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
            return false;
        }
    }

    public boolean removeTrackFromPlaylist(String playlistId, String trackId) {
        if (playlistId == null || playlistId.isEmpty() || trackId == null || trackId.isEmpty() || !pg.isConfigured()) return false;
        long now = System.currentTimeMillis();
        try {
            pg.exec(
                "DELETE FROM music.playlist_tracks WHERE playlist_id = " +
                SupabasePgClient.sqlLit(playlistId) + " AND track_id = " + SupabasePgClient.sqlLit(trackId)
            );
            pg.exec("UPDATE music.playlists SET updated_at = " + now + " WHERE id = " + SupabasePgClient.sqlLit(playlistId));
            lastError = "";
            return true;
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
            return false;
        }
    }

    public String saveJsonTracksAsPlaylist(String name, String tracksJsonArray) {
        String pid = createPlaylist(name);
        if (pid.isEmpty()) return "";
        try {
            JSONArray arr = new JSONArray(tracksJsonArray);
            upsertTracksFromJsonArray(arr);
            long now = System.currentTimeMillis();
            StringBuilder vals = new StringBuilder();
            int count = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject t = arr.optJSONObject(i);
                if (t == null) continue;
                String tid = t.optString("id", "");
                if (tid.isEmpty() || tid.startsWith("local:")) continue;
                if (count > 0) vals.append(',');
                vals.append('(')
                    .append(SupabasePgClient.sqlLit(pid)).append(',')
                    .append(SupabasePgClient.sqlLit(tid)).append(',')
                    .append(count).append(',')
                    .append(now)
                    .append(')');
                count++;
                if (count >= 120) break;
            }
            if (count > 0) {
                pg.exec(
                    "INSERT INTO music.playlist_tracks (playlist_id, track_id, position, added_at) VALUES " +
                    vals + " ON CONFLICT (playlist_id, track_id) DO NOTHING"
                );
            }
            lastError = "";
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
        }
        return pid;
    }

    public int getLikedTrackCount() {
        if (!pg.isConfigured()) return 0;
        ensureUserTables();
        try {
            String sql = isLoggedIn()
                ? ("SELECT COUNT(*) AS cnt FROM music.user_track_state WHERE user_id = " + SupabasePgClient.sqlLit(activeUserId) + " AND is_liked = TRUE")
                : "SELECT COUNT(*) AS cnt FROM music.tracks WHERE source <> 'local' AND is_liked = TRUE";
            List<Map<String, String>> rows = pg.query(sql);
            if (!rows.isEmpty()) return parseIntSafe(rows.get(0).get("cnt"));
        } catch (Throwable ignored) {}
        return 0;
    }

    public JSONArray listPlaylists() {
        JSONArray arr = new JSONArray();
        if (!pg.isConfigured()) return arr;
        ensureUserTables();
        // Strict per-user isolation: show user's own playlists + system starter playlists ONLY!
        String ownerCond = isLoggedIn()
            ? ("(p.owner_id = " + SupabasePgClient.sqlLit(activeUserId) + " OR p.is_system = TRUE)")
            : "(COALESCE(p.owner_id, 'default') = 'default' OR p.is_system = TRUE)";
        String sql = "SELECT p.id, p.name, COALESCE(p.description,'') AS description, p.is_system, " +
            "COALESCE(NULLIF(p.cover_url,''), (" +
            "  SELECT NULLIF(t.thumbnail_url,'') FROM music.playlist_tracks pt2 " +
            "  JOIN music.tracks t ON t.id = pt2.track_id " +
            "  WHERE pt2.playlist_id = p.id ORDER BY pt2.position ASC, pt2.added_at ASC LIMIT 1" +
            "), '') AS cover_url, " +
            "COUNT(pt.track_id) AS track_count " +
            "FROM music.playlists p " +
            "LEFT JOIN music.playlist_tracks pt ON pt.playlist_id = p.id " +
            "WHERE " + ownerCond + " " +
            "GROUP BY p.id, p.name, p.description, p.cover_url, p.is_system, p.updated_at " +
            "ORDER BY p.is_system ASC, p.updated_at DESC LIMIT 60";
        try {
            List<Map<String, String>> rows = pg.query(sql);
            lastError = "";
            for (Map<String, String> r : rows) {
                JSONObject o = new JSONObject();
                o.put("id", r.get("id"));
                o.put("name", r.get("name"));
                o.put("description", nonNull(r.get("description")));
                o.put("coverUrl", nonNull(r.get("cover_url")));
                o.put("trackCount", parseIntSafe(r.get("track_count")));
                o.put("isSystem", "t".equalsIgnoreCase(r.get("is_system")));
                arr.put(o);
            }
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
        }
        return arr;
    }

    public String queryPlaylistTracksJson(String playlistId) {
        if (playlistId == null || playlistId.isEmpty() || !pg.isConfigured()) return "[]";
        ensureUserTables();
        String sql;
        if (isLoggedIn()) {
            String uLit = SupabasePgClient.sqlLit(activeUserId);
            sql = "SELECT t.id, t.source, COALESCE(t.video_id,'') AS video_id, COALESCE(t.stream_url,'') AS stream_url, " +
                "t.title, t.artist, COALESCE(t.album,'') AS album, COALESCE(t.duration_sec,0) AS duration_sec, " +
                "COALESCE(t.thumbnail_url,'') AS thumbnail_url, COALESCE(t.mood,'') AS mood, " +
                "COALESCE(t.release_year,0) AS release_year, COALESCE(t.trend_score,0) AS trend_score, " +
                "COALESCE(u.is_liked,FALSE) AS is_liked, COALESCE(u.play_count,0) AS play_count " +
                "FROM music.tracks t INNER JOIN music.playlist_tracks pt ON pt.track_id = t.id " +
                "LEFT JOIN music.user_track_state u ON u.track_id = t.id AND u.user_id = " + uLit + " " +
                "WHERE pt.playlist_id = " + SupabasePgClient.sqlLit(playlistId) + " " +
                "ORDER BY pt.position ASC, pt.added_at ASC LIMIT 250";
        } else {
            sql = "SELECT t.id, t.source, COALESCE(t.video_id,'') AS video_id, COALESCE(t.stream_url,'') AS stream_url, " +
                "t.title, t.artist, COALESCE(t.album,'') AS album, COALESCE(t.duration_sec,0) AS duration_sec, " +
                "COALESCE(t.thumbnail_url,'') AS thumbnail_url, COALESCE(t.mood,'') AS mood, " +
                "COALESCE(t.release_year,0) AS release_year, COALESCE(t.trend_score,0) AS trend_score, " +
                "COALESCE(t.is_liked,FALSE) AS is_liked, COALESCE(t.play_count,0) AS play_count " +
                "FROM music.tracks t INNER JOIN music.playlist_tracks pt ON pt.track_id = t.id " +
                "WHERE pt.playlist_id = " + SupabasePgClient.sqlLit(playlistId) + " " +
                "ORDER BY pt.position ASC, pt.added_at ASC LIMIT 250";
        }
        try {
            List<Map<String, String>> rows = pg.query(sql);
            lastError = "";
            return rowsToTracksJsonArray(rows).toString();
        } catch (Throwable e) {
            lastError = e.getMessage() != null ? e.getMessage() : e.toString();
            return "[]";
        }
    }

    private static JSONArray rowsToTracksJsonArray(List<Map<String, String>> rows) {
        JSONArray arr = new JSONArray();
        for (Map<String, String> r : rows) {
            try {
                String id = nonNull(r.get("id"));
                String source = nonNull(r.get("source"));
                String videoId = nonNull(r.get("video_id"));
                String streamUrl = nonNull(r.get("stream_url"));
                if (streamUrl.isEmpty() && "audius".equals(source)) {
                    String aid = !videoId.isEmpty() ? videoId : id.replace("aud:", "");
                    if (!aid.isEmpty()) {
                        streamUrl = StandaloneClient.getActiveAudiusHost() + "/v1/tracks/" + aid + "/stream?app_name=LokalFM";
                    }
                }
                JSONObject o = new JSONObject();
                o.put("id", id);
                o.put("source", source);
                o.put("videoId", videoId);
                o.put("streamUrl", streamUrl);
                o.put("title", nonNull(r.get("title")));
                o.put("artist", nonNull(r.get("artist")));
                o.put("album", nonNull(r.get("album")));
                o.put("durationSec", parseIntSafe(r.get("duration_sec")));
                o.put("thumbnailUrl", nonNull(r.get("thumbnail_url")));
                o.put("mood", nonNull(r.get("mood")));
                o.put("releaseYear", parseIntSafe(r.get("release_year")));
                o.put("trendScore", parseLongSafe(r.get("trend_score")));
                o.put("isLiked", "t".equalsIgnoreCase(r.get("is_liked")));
                o.put("playCount", parseIntSafe(r.get("play_count")));
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    // PBKDF2-HMAC-SHA256 password hashing (10,000 iterations, random 16-byte salt)
    private static String hashPassword(String password) throws Exception {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        byte[] dk = pbkdf2(password.getBytes(StandardCharsets.UTF_8), salt, 10_000);
        return "pbkdf2$10000$" + toHex(salt) + "$" + toHex(dk);
    }

    private static boolean verifyPassword(String password, String stored) {
        try {
            String[] parts = stored.split("\\$");
            if (parts.length != 4 || !"pbkdf2".equals(parts[0])) return false;
            int iter = Integer.parseInt(parts[1]);
            byte[] salt = fromHex(parts[2]);
            byte[] expected = fromHex(parts[3]);
            byte[] actual = pbkdf2(password.getBytes(StandardCharsets.UTF_8), salt, iter);
            if (actual.length != expected.length) return false;
            int diff = 0;
            for (int i = 0; i < actual.length; i++) diff |= (actual[i] ^ expected[i]);
            return diff == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static byte[] pbkdf2(byte[] password, byte[] salt, int iterations) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(password, "HmacSHA256"));
        byte[] s1 = new byte[salt.length + 4];
        System.arraycopy(salt, 0, s1, 0, salt.length);
        s1[salt.length + 3] = 1;
        byte[] u = mac.doFinal(s1);
        byte[] out = u.clone();
        for (int i = 1; i < iterations; i++) {
            u = mac.doFinal(u);
            for (int j = 0; j < out.length; j++) out[j] ^= u[j];
        }
        return out;
    }

    private static String randomHex(int numBytes) {
        byte[] b = new byte[numBytes];
        new SecureRandom().nextBytes(b);
        return toHex(b);
    }

    private static String toHex(byte[] b) {
        char[] h = "0123456789abcdef".toCharArray();
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xFF;
            out[i * 2] = h[v >>> 4];
            out[i * 2 + 1] = h[v & 0x0F];
        }
        return new String(out);
    }

    private static byte[] fromHex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String nonNull(String s) { return s != null ? s : ""; }
    private static int parseIntSafe(String s) {
        try { return s != null ? Integer.parseInt(s.trim()) : 0; } catch (Throwable t) { return 0; }
    }
    private static long parseLongSafe(String s) {
        try { return s != null ? Long.parseLong(s.trim()) : 0L; } catch (Throwable t) { return 0L; }
    }

    public static final class AuthResult {
        public final boolean ok;
        public final String userId, username, displayName, error;
        private AuthResult(boolean ok, String uid, String u, String d, String err) {
            this.ok = ok; this.userId = uid; this.username = u; this.displayName = d; this.error = err;
        }
        public static AuthResult ok(String uid, String u, String d) { return new AuthResult(true, uid, u, d, ""); }
        public static AuthResult fail(String err) { return new AuthResult(false, "", "", "", err); }
    }
}
