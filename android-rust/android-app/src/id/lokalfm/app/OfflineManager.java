package id.lokalfm.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Spotify-style Offline Playlist Manager for Android:
 * - Downloads YouTube VISIONOS audio-only HLS MPEG-TS segments directly into a single playable .ts file
 *   inside app-private storage (zero FFmpeg, zero external binaries, native Android MediaPlayer seek support).
 * - Stores offline playlist metadata & tracklists in offline_playlists.json so Pustaka -> Offline works
 *   100% without internet / in Airplane Mode.
 * - Garbage-collects unreferenced audio files when a playlist is removed from Offline Mode.
 */
public final class OfflineManager {
    private static volatile OfflineManager instance;

    private final File audioDir;
    private final File manifestFile;
    private final Object lock = new Object();

    public interface ProgressListener {
        void onProgress(int completed, int total, String currentTitle);
    }

    public static final class DownloadReport {
        public final int total;
        public final int saved;
        public final int failed;
        public final long totalBytes;

        public DownloadReport(int total, int saved, int failed, long totalBytes) {
            this.total = total;
            this.saved = saved;
            this.failed = failed;
            this.totalBytes = totalBytes;
        }
    }

    public static OfflineManager get(Context ctx) {
        if (instance == null) {
            synchronized (OfflineManager.class) {
                if (instance == null) {
                    instance = new OfflineManager(ctx.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private OfflineManager(Context appCtx) {
        this.audioDir = new File(appCtx.getFilesDir(), "offline_audio");
        if (!audioDir.exists()) audioDir.mkdirs();
        this.manifestFile = new File(appCtx.getFilesDir(), "offline_playlists.json");
    }

    private static String safeFileKey(String trackId) {
        if (trackId == null) return "unknown";
        return trackId.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    public File getOfflineAudioFile(String trackId) {
        if (trackId == null || trackId.trim().isEmpty()) return null;
        File f = new File(audioDir, safeFileKey(trackId) + ".ts");
        if (f.exists() && f.length() > 4096) return f;
        File m = new File(audioDir, safeFileKey(trackId) + ".m4a");
        if (m.exists() && m.length() > 4096) return m;
        return null;
    }

    public String getOfflineAudioPath(String trackId) {
        File f = getOfflineAudioFile(trackId);
        return f != null ? f.getAbsolutePath() : "";
    }

    public boolean isTrackOffline(String trackId) {
        return getOfflineAudioFile(trackId) != null;
    }

    private JSONObject readManifestLocked() {
        if (!manifestFile.exists()) {
            try {
                JSONObject root = new JSONObject();
                root.put("playlists", new JSONArray());
                return root;
            } catch (Throwable ignored) {
                return new JSONObject();
            }
        }
        try (FileInputStream fis = new FileInputStream(manifestFile)) {
            byte[] buf = new byte[(int) manifestFile.length()];
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r <= 0) break;
                off += r;
            }
            JSONObject obj = new JSONObject(new String(buf, 0, off, StandardCharsets.UTF_8));
            if (!obj.has("playlists")) obj.put("playlists", new JSONArray());
            return obj;
        } catch (Throwable ignored) {
            JSONObject fallback = new JSONObject();
            try { fallback.put("playlists", new JSONArray()); } catch (Throwable ignored2) {}
            return fallback;
        }
    }

    private void writeManifestLocked(JSONObject root) {
        File tmp = new File(manifestFile.getParentFile(), "offline_playlists.json.tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
            fos.flush();
        } catch (Throwable ignored) {
            return;
        }
        if (manifestFile.exists()) manifestFile.delete();
        tmp.renameTo(manifestFile);
    }

    public boolean isPlaylistOffline(String playlistId) {
        if (playlistId == null || playlistId.isEmpty()) return false;
        synchronized (lock) {
            JSONArray pls = readManifestLocked().optJSONArray("playlists");
            if (pls == null) return false;
            for (int i = 0; i < pls.length(); i++) {
                JSONObject p = pls.optJSONObject(i);
                if (p != null && playlistId.equals(p.optString("id"))) return true;
            }
            return false;
        }
    }

    public JSONArray listOfflinePlaylists() {
        synchronized (lock) {
            JSONArray pls = readManifestLocked().optJSONArray("playlists");
            JSONArray out = new JSONArray();
            if (pls == null) return out;
            for (int i = 0; i < pls.length(); i++) {
                JSONObject p = pls.optJSONObject(i);
                if (p == null) continue;
                try {
                    JSONArray tracks = p.optJSONArray("tracks");
                    int total = tracks != null ? tracks.length() : 0;
                    int ready = 0;
                    for (int j = 0; j < total; j++) {
                        JSONObject t = tracks.optJSONObject(j);
                        if (t != null && isTrackOffline(t.optString("id"))) ready++;
                    }
                    JSONObject copy = new JSONObject();
                    copy.put("id", p.optString("id"));
                    copy.put("name", p.optString("name", "Playlist Offline"));
                    copy.put("description", "Mode Offline · " + ready + "/" + total + " lagu tersimpan");
                    copy.put("coverUrl", p.optString("coverUrl", ""));
                    copy.put("trackCount", ready);
                    copy.put("isOffline", true);
                    out.put(copy);
                } catch (Throwable ignored) {}
            }
            return out;
        }
    }

    public String getOfflinePlaylistTracksJson(String playlistId) {
        synchronized (lock) {
            JSONArray pls = readManifestLocked().optJSONArray("playlists");
            if (pls != null) {
                for (int i = 0; i < pls.length(); i++) {
                    JSONObject p = pls.optJSONObject(i);
                    if (p != null && playlistId.equals(p.optString("id"))) {
                        JSONArray tracks = p.optJSONArray("tracks");
                        return tracks != null ? tracks.toString() : "[]";
                    }
                }
            }
            return "[]";
        }
    }

    public long getTotalOfflineBytes() {
        long sum = 0;
        File[] files = audioDir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isFile()) sum += f.length();
            }
        }
        return sum;
    }

    public boolean removePlaylistOffline(String playlistId) {
        synchronized (lock) {
            JSONObject root = readManifestLocked();
            JSONArray pls = root.optJSONArray("playlists");
            if (pls == null) return false;
            JSONArray next = new JSONArray();
            Set<String> stillReferenced = new HashSet<>();
            boolean removed = false;
            for (int i = 0; i < pls.length(); i++) {
                JSONObject p = pls.optJSONObject(i);
                if (p == null) continue;
                if (playlistId.equals(p.optString("id"))) {
                    removed = true;
                    continue;
                }
                next.put(p);
                JSONArray trs = p.optJSONArray("tracks");
                if (trs != null) {
                    for (int j = 0; j < trs.length(); j++) {
                        JSONObject t = trs.optJSONObject(j);
                        if (t != null) stillReferenced.add(safeFileKey(t.optString("id")));
                    }
                }
            }
            try { root.put("playlists", next); } catch (Throwable ignored) {}
            writeManifestLocked(root);

            // Garbage-collect audio files no longer needed by any remaining offline playlist
            File[] files = audioDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    String name = f.getName();
                    int dot = name.lastIndexOf('.');
                    String key = dot > 0 ? name.substring(0, dot) : name;
                    if (!stillReferenced.contains(key)) {
                        f.delete();
                    }
                }
            }
            return removed;
        }
    }

    /**
     * Downloads all tracks of a playlist into app-private offline storage.
     */
    public DownloadReport downloadPlaylistOffline(
        String playlistId,
        String playlistName,
        String coverUrl,
        JSONArray tracks,
        ProgressListener listener
    ) {
        int total = tracks != null ? tracks.length() : 0;
        int saved = 0;
        int failed = 0;
        JSONArray savedTracks = new JSONArray();

        for (int i = 0; i < total; i++) {
            JSONObject tr = tracks.optJSONObject(i);
            if (tr == null) continue;
            String id = tr.optString("id", "");
            String title = tr.optString("title", "Lagu");
            if (listener != null) listener.onProgress(i, total, title);

            if (isTrackOffline(id)) {
                saved++;
                savedTracks.put(tr);
                persistPlaylistEntry(playlistId, playlistName, coverUrl, savedTracks);
                continue;
            }
            boolean ok = downloadSingleTrack(tr);
            if (ok) {
                saved++;
                savedTracks.put(tr);
                persistPlaylistEntry(playlistId, playlistName, coverUrl, savedTracks);
            } else {
                failed++;
            }
        }
        if (listener != null) listener.onProgress(total, total, "Selesai");
        return new DownloadReport(total, saved, failed, getTotalOfflineBytes());
    }

    private void persistPlaylistEntry(String playlistId, String playlistName, String coverUrl, JSONArray savedTracks) {
        if (savedTracks == null || savedTracks.length() == 0) return;
        synchronized (lock) {
            JSONObject root = readManifestLocked();
            JSONArray pls = root.optJSONArray("playlists");
            JSONArray next = new JSONArray();
            if (pls != null) {
                for (int i = 0; i < pls.length(); i++) {
                    JSONObject p = pls.optJSONObject(i);
                    if (p != null && !playlistId.equals(p.optString("id"))) {
                        next.put(p);
                    }
                }
            }
            try {
                JSONObject entry = new JSONObject();
                entry.put("id", playlistId);
                entry.put("name", playlistName);
                entry.put("coverUrl", coverUrl != null ? coverUrl : "");
                entry.put("savedAt", System.currentTimeMillis());
                entry.put("tracks", savedTracks);
                next.put(entry);
                root.put("playlists", next);
                writeManifestLocked(root);
            } catch (Throwable ignored) {}
        }
    }

    public boolean downloadSingleTrack(JSONObject tr) {
        String id = tr.optString("id", "");
        if (id.isEmpty()) return false;
        if (isTrackOffline(id)) return true;

        String source = tr.optString("source", "youtube");
        String streamUrl = tr.optString("streamUrl", "");
        String vid = tr.optString("videoId", "");
        if (vid.isEmpty() && id.startsWith("yt:")) vid = id.substring(3);

        // 1. Direct non-HLS audio stream (e.g. Audius MP3/M4A)
        if ("audius".equals(source) && !streamUrl.isEmpty()) {
            File target = new File(audioDir, safeFileKey(id) + ".m4a");
            return downloadDirectUrlToFile(streamUrl, target, "LokalFM-Android-Rust/3.0");
        }

        // 2. YouTube VISIONOS audio-only HLS (.m3u8 -> MPEG-TS segments concatenated into single .ts)
        if (vid.isEmpty()) return false;
        String m3u8Url = StandaloneClient.resolveYouTubeHlsAudioUrl(vid);
        if (m3u8Url.isEmpty()) return false;

        File tmp = new File(audioDir, safeFileKey(id) + ".ts.part");
        File dest = new File(audioDir, safeFileKey(id) + ".ts");
        try {
            String playlistText = StandaloneClient.httpGet(m3u8Url, 6000, 12000, StandaloneClient.VISIONOS_UA);
            List<String> segUrls = new ArrayList<>();
            for (String rawLine : playlistText.split("\n")) {
                String line = rawLine.trim();
                if (!line.isEmpty() && !line.startsWith("#") && line.startsWith("http")) {
                    segUrls.add(line);
                }
            }
            if (segUrls.isEmpty()) return false;

            long totalWritten = 0;
            try (BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 65536)) {
                byte[] buf = new byte[16384];
                for (String segUrl : segUrls) {
                    boolean segOk = false;
                    for (int attempt = 0; attempt < 2 && !segOk; attempt++) {
                        HttpURLConnection conn = null;
                        try {
                            conn = (HttpURLConnection) new URL(segUrl).openConnection();
                            conn.setConnectTimeout(6000);
                            conn.setReadTimeout(12000);
                            conn.setRequestProperty("User-Agent", StandaloneClient.VISIONOS_UA);
                            int code = conn.getResponseCode();
                            if (code >= 200 && code < 300) {
                                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384)) {
                                    int n;
                                    while ((n = in.read(buf)) != -1) {
                                        out.write(buf, 0, n);
                                        totalWritten += n;
                                    }
                                }
                                segOk = true;
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            if (conn != null) conn.disconnect();
                        }
                    }
                    if (!segOk) {
                        tmp.delete();
                        return false;
                    }
                }
                out.flush();
            }

            if (totalWritten < 8192) {
                tmp.delete();
                return false;
            }
            if (dest.exists()) dest.delete();
            return tmp.renameTo(dest);
        } catch (Throwable ignored) {
            if (tmp.exists()) tmp.delete();
            return false;
        }
    }

    private boolean downloadDirectUrlToFile(String urlStr, File dest, String ua) {
        File tmp = new File(dest.getParentFile(), dest.getName() + ".part");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", ua);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return false;
            long written = 0;
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), 16384);
                 BufferedOutputStream out = new BufferedOutputStream(new FileOutputStream(tmp), 32768)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    written += n;
                }
                out.flush();
            }
            if (written < 8192) {
                tmp.delete();
                return false;
            }
            if (dest.exists()) dest.delete();
            return tmp.renameTo(dest);
        } catch (Throwable ignored) {
            if (tmp.exists()) tmp.delete();
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
