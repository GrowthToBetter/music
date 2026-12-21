package id.lokalfm.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Hardened Android ForegroundService for reliable background playback on low-spec devices:
 * - AudioFocus (ducking on notifications, pause on calls)
 * - ACTION_AUDIO_BECOMING_NOISY (pause when headphones unplug)
 * - MediaSession + Notification.MediaStyle (lock-screen & Bluetooth controls)
 * - PARTIAL_WAKE_LOCK (survives screen lock)
 * - Standalone Autoplay refill + Rust Sleep Timer 5s fade-out
 */
public class MusicPlaybackService extends Service {
    public static final String ACTION_PLAY_INDEX = "id.lokalfm.PLAY_INDEX";
    public static final String ACTION_JUMP_QUEUE = "id.lokalfm.JUMP_QUEUE";
    public static final String ACTION_TOGGLE = "id.lokalfm.TOGGLE";
    public static final String ACTION_NEXT = "id.lokalfm.NEXT";
    public static final String ACTION_PREV = "id.lokalfm.PREV";
    public static final String ACTION_SEEK = "id.lokalfm.SEEK";
    public static final String ACTION_STOP = "id.lokalfm.STOP";
    public static final String ACTION_REQUEST_STATE = "id.lokalfm.REQUEST_STATE";
    public static final String ACTION_SLEEP_UPDATED = "id.lokalfm.SLEEP_UPDATED";
    public static final String ACTION_QUEUE_CHANGED = "id.lokalfm.QUEUE_CHANGED";
    public static final String ACTION_BROADCAST_STATE = "id.lokalfm.STATE_UPDATE";

    private static final String CHANNEL_ID = "lokalfm_playback";
    private static final int NOTIF_ID = 1001;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService preloadWorker = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicLong playGen = new AtomicLong(0);
    private Runnable pendingRetryRunnable;
    private MediaPlayer mediaPlayer;
    private MediaPlayer nextMediaPlayer;
    private MediaSession mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest;

    private volatile String currentTrackId = "";
    private volatile String currentVideoId = "";
    private volatile String currentSource = "youtube";
    private volatile String currentTitle = "Belum ada lagu";
    private volatile String currentArtist = "Pilih lagu untuk mulai";
    private volatile String currentThumbUrl = "";
    private volatile String currentMood = "";
    private volatile String currentStreamUrl = "";
    private volatile String currentStreamUa = StandaloneClient.VISIONOS_UA;
    private volatile boolean currentIsOffline = false;
    private volatile long playbackStartedAtMs = 0L;
    private volatile boolean stallRecoveredCurrent = false;

    // Two-stage next-track preload: Stage 1 caches URL (zero idle socket), Stage 2 prepares MediaPlayer <=22s before end
    private volatile long preloadGen = 0L;
    private volatile boolean preloadInFlight = false;
    private volatile boolean smartRefillInFlight = false;
    private volatile boolean nextUrlCached = false;
    private volatile boolean nextPlayerReady = false;
    private volatile long preloadedReadyAtMs = 0L;
    private volatile String preloadedTrackId = "";
    private volatile String preloadedVideoId = "";
    private volatile String preloadedSource = "youtube";
    private volatile String preloadedTitle = "";
    private volatile String preloadedArtist = "";
    private volatile String preloadedThumbUrl = "";
    private volatile String preloadedMood = "";
    private volatile String preloadedStreamUrl = "";
    private volatile String preloadedStreamUa = StandaloneClient.VISIONOS_UA;
    private volatile boolean preloadedIsOffline = false;
    private volatile String failedPreloadTrackId = "";
    private volatile boolean isPlaying = false;
    private volatile boolean isBuffering = false;
    private volatile boolean retriedCurrent = false;
    private volatile boolean pausedByFocusLoss = false;
    private volatile boolean inForeground = false;
    private volatile boolean tickerRunning = false;
    private volatile float focusScale = 1.0f;
    private volatile float sleepScale = 1.0f;
    private volatile long sleepRemainingSec = 0;
    private volatile String sleepMode = "off";

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            focusScale = 0.25f;
            applyEffectiveVolume();
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (isPlaying) {
                pausedByFocusLoss = true;
                pausePlayback();
            }
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            pausedByFocusLoss = false;
            pausePlayback();
        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
            focusScale = 1.0f;
            applyEffectiveVolume();
            if (pausedByFocusLoss) {
                pausedByFocusLoss = false;
                resumePlayback();
            }
        }
    };

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                pausePlayback();
            }
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (RustBridge.isLoaded()) {
                try {
                    String sleepJson = RustBridge.tickSleepJson(System.currentTimeMillis());
                    JSONObject st = new JSONObject(sleepJson);
                    sleepMode = st.optString("mode", "off");
                    sleepRemainingSec = st.optLong("remainingSec", 0);
                    sleepScale = (float) st.optDouble("volumeScale", 1.0);
                    applyEffectiveVolume();
                    if (st.optBoolean("shouldPause", false) && isPlaying) {
                        pausePlayback();
                    }
                } catch (Throwable ignored) {}
            }
            if (isPlaying && !isBuffering) {
                checkStallWatchdog();
                maybeTriggerNextPreload();
                maybeRefillSmartPoolAsync();
            }
            broadcastState();
            if (isPlaying || isBuffering || !"off".equals(sleepMode)) {
                mainHandler.postDelayed(this, 1000);
            } else {
                tickerRunning = false;
            }
        }
    };

    private void ensureTickerRunning() {
        if (!tickerRunning) {
            tickerRunning = true;
            mainHandler.removeCallbacks(ticker);
            mainHandler.postDelayed(ticker, 500);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        createChannel();
        initMediaSession();
        registerReceiver(noisyReceiver, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "LokalFM Pemutaran", NotificationManager.IMPORTANCE_LOW
            );
            ch.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private void initMediaSession() {
        mediaSession = new MediaSession(this, "LokalFMRust");
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resumePlayback(); }
            @Override public void onPause() { pausePlayback(); }
            @Override public void onSkipToNext() { playNextAsync(false); }
            @Override public void onSkipToPrevious() { playPrevAsync(); }
            @Override public void onSeekTo(long pos) { seekToMs((int) pos); }
        });
        mediaSession.setActive(true);
    }

    private void applyEffectiveVolume() {
        if (mediaPlayer != null) {
            float v = Math.max(0f, Math.min(1f, focusScale * sleepScale));
            try { mediaPlayer.setVolume(v, v); } catch (Throwable ignored) {}
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_STICKY;
        String action = intent.getAction();
        boolean launchedAsFg = intent.getBooleanExtra("asForeground", false);
        if (launchedAsFg && !inForeground) {
            startAsForeground();
        }
        if (ACTION_PLAY_INDEX.equals(action)) {
            int idx = intent.getIntExtra("index", 0);
            long gen = beginNewPlaybackGeneration();
            if (!inForeground) startAsForeground();
            worker.execute(() -> {
                if (gen != playGen.get()) return;
                playFromRustPayload(RustBridge.playFromLastList(idx), gen);
            });
        } else if (ACTION_JUMP_QUEUE.equals(action)) {
            int idx = intent.getIntExtra("index", 0);
            long gen = beginNewPlaybackGeneration();
            if (!inForeground) startAsForeground();
            worker.execute(() -> {
                if (gen != playGen.get()) return;
                playFromRustPayload(RustBridge.jumpQueue(idx), gen);
            });
        } else if (ACTION_TOGGLE.equals(action)) {
            if (isPlaying) pausePlayback(); else resumePlayback();
        } else if (ACTION_NEXT.equals(action)) {
            playNextAsync(false);
        } else if (ACTION_PREV.equals(action)) {
            playPrevAsync();
        } else if (ACTION_SEEK.equals(action)) {
            seekToMs(intent.getIntExtra("positionMs", 0));
        } else if (ACTION_SLEEP_UPDATED.equals(action)) {
            ensureTickerRunning();
            broadcastState();
        } else if (ACTION_QUEUE_CHANGED.equals(action)) {
            releasePreloadedPlayer();
            failedPreloadTrackId = "";
            if (isPlaying && !isBuffering) {
                maybeTriggerNextPreload();
                maybeRefillSmartPoolAsync();
            }
            broadcastState();
        } else if (ACTION_REQUEST_STATE.equals(action)) {
            broadcastState();
        } else if (ACTION_STOP.equals(action)) {
            beginNewPlaybackGeneration();
            releasePreloadedPlayer();
            releasePlayer();
            inForeground = false;
            stopForeground(true);
            stopSelf();
        }
        return START_STICKY;
    }

    /**
     * Atomically invalidates all in-flight network resolves, retries, preloads, and stale MediaPlayer callbacks.
     * Prevents Bug 1 (stuck tracks & phantom random shuffles when switching from playlist to searched track).
     */
    private long beginNewPlaybackGeneration() {
        long gen = playGen.incrementAndGet();
        if (pendingRetryRunnable != null) {
            mainHandler.removeCallbacks(pendingRetryRunnable);
            pendingRetryRunnable = null;
        }
        return gen;
    }

    private void playNextAsync(boolean autoEnd) {
        final long gen = beginNewPlaybackGeneration();
        worker.execute(() -> {
            if (gen != playGen.get() || !RustBridge.isLoaded()) return;
            String nextPayload = RustBridge.nextTrack(autoEnd);
            if (gen != playGen.get()) return;
            if (nextPayload != null && nextPayload.contains("\"stoppedBySleep\":true")) {
                mainHandler.post(() -> {
                    if (gen != playGen.get()) return;
                    releasePreloadedPlayer();
                    sleepMode = "off";
                    sleepRemainingSec = 0;
                    pausePlayback();
                });
                return;
            }
            if ((nextPayload == null || nextPayload.length() < 5) && RustBridge.isAutoplayEnabled()) {
                int added = StandaloneClient.refillSmartShuffleTracks(
                    getApplicationContext(), currentTitle, currentArtist, currentMood
                );
                if (gen != playGen.get()) return;
                if (added > 0) {
                    nextPayload = RustBridge.nextTrack(false);
                }
            }
            if (gen != playGen.get()) return;
            // Instant gapless promotion ONLY if preloaded player is ready AND fresh (< 45s old)
            if (nextPayload != null && nextPayload.length() >= 5 && !preloadedTrackId.isEmpty()) {
                try {
                    JSONObject nextObj = new JSONObject(nextPayload);
                    JSONObject nextTr = nextObj.optJSONObject("track");
                    String nextId = nextTr != null ? nextTr.optString("id", "") : "";
                    long ageMs = System.currentTimeMillis() - preloadedReadyAtMs;
                    if (!nextId.isEmpty() && nextId.equals(preloadedTrackId)) {
                        if (nextPlayerReady && (preloadedIsOffline || ageMs <= 45_000L)) {
                            SupabaseMusicRepo.get(getApplicationContext()).recordPlay(nextId);
                            StandaloneClient.syncTasteProfile(getApplicationContext(), false);
                            final String fallbackPayload = nextPayload;
                            mainHandler.post(() -> {
                                if (gen != playGen.get()) return;
                                if (!promotePreloadedPlayer(nextId, gen)) {
                                    worker.execute(() -> {
                                        if (gen == playGen.get()) playFromRustPayload(fallbackPayload, gen);
                                    });
                                }
                            });
                            return;
                        } else if (nextUrlCached && !preloadedStreamUrl.isEmpty()) {
                            // Stage-1 URL already resolved! Skip YouTube API roundtrip and start fresh MediaPlayer directly.
                            final String cId = preloadedTrackId, cVid = preloadedVideoId, cSrc = preloadedSource;
                            final String cTitle = preloadedTitle, cArtist = preloadedArtist;
                            final String cThumb = preloadedThumbUrl, cMood = preloadedMood;
                            final String cUrl = preloadedStreamUrl, cUa = preloadedStreamUa;
                            final boolean cOff = preloadedIsOffline;
                            SupabaseMusicRepo.get(getApplicationContext()).recordPlay(cId);
                            StandaloneClient.syncTasteProfile(getApplicationContext(), false);
                            mainHandler.post(() -> {
                                if (gen != playGen.get()) return;
                                android.util.Log.i("LokalFM-Preload", "FAST_URL_START cached URL for: " + cTitle);
                                startStream(gen, cId, cVid, cSrc, cTitle, cArtist, cThumb, cMood, cUrl, cUa, cOff, false);
                            });
                            return;
                        }
                    }
                } catch (Throwable ignored) {}
            }
            playFromRustPayload(nextPayload, gen);
        });
    }

    private void playPrevAsync() {
        if (safePosition() > 3000) {
            seekToMs(0);
            return;
        }
        final long gen = beginNewPlaybackGeneration();
        worker.execute(() -> {
            if (gen != playGen.get()) return;
            playFromRustPayload(RustBridge.prevTrack(), gen);
        });
    }

    private void playFromRustPayload(String jsonStr, long gen) {
        if (gen != playGen.get()) return;
        if (jsonStr == null || jsonStr.length() < 5) {
            mainHandler.post(() -> {
                if (gen != playGen.get()) return;
                isPlaying = false;
                isBuffering = false;
                updateNotificationAndSession();
                broadcastState();
            });
            return;
        }
        try {
            JSONObject obj = new JSONObject(jsonStr);
            JSONObject track = obj.optJSONObject("track");
            String streamUrl = obj.optString("streamUrl", "");
            if (track == null) return;

            String id = track.optString("id", "");
            String title = track.optString("title", "Untitled");
            String artist = track.optString("artist", "Unknown Artist");
            String thumb = track.optString("thumbnailUrl", "");
            String mood = track.optString("mood", "");
            String source = track.optString("source", "youtube");
            String videoId = track.optString("videoId", "");
            if (videoId.isEmpty() && id.startsWith("yt:")) videoId = id.substring(3);
            if (thumb.isEmpty() && !videoId.isEmpty()) {
                thumb = "https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg";
            }

            // Immediately show buffering state & release old player so old track cannot leak or stall
            final String showThumb = thumb;
            final String fVid = videoId;
            final String fSrc = source;
            mainHandler.post(() -> {
                if (gen != playGen.get()) return;
                releasePreloadedPlayer();
                releasePlayer();
                currentTrackId = id;
                currentVideoId = fVid;
                currentSource = fSrc;
                currentTitle = title;
                currentArtist = artist;
                currentThumbUrl = showThumb;
                currentMood = mood;
                isBuffering = true;
                isPlaying = false;
                startAsForeground();
                updateNotificationAndSession();
                broadcastState();
            });

            // 1. Offline-First Check: play local downloaded audio immediately with zero network!
            String offlinePath = OfflineManager.get(getApplicationContext()).getOfflineAudioPath(id);
            if (!offlinePath.isEmpty()) {
                if (gen != playGen.get()) return;
                mainHandler.post(() -> {
                    if (gen != playGen.get()) return;
                    startStream(gen, id, fVid, fSrc, title, artist, showThumb, mood, offlinePath, "", true, false);
                });
                return;
            }

            String ua = StandaloneClient.VISIONOS_UA;
            if (streamUrl.contains("/api/stream/")) {
                String pcBase = streamUrl.substring(0, streamUrl.indexOf("/api/stream/"));
                if (!StandaloneClient.isPcServerAlive(pcBase)) {
                    streamUrl = "";
                } else {
                    ua = "LokalFM-Android-Rust/3.0";
                }
            }

            if (streamUrl.isEmpty() && !videoId.isEmpty() && !"audius".equals(source)) {
                streamUrl = StandaloneClient.resolveYouTubeHlsAudioUrl(videoId);
                ua = StandaloneClient.VISIONOS_UA;
            }
            if (gen != playGen.get()) return;
            if (streamUrl.isEmpty()) {
                mainHandler.post(() -> {
                    if (gen != playGen.get()) return;
                    isBuffering = false;
                    isPlaying = false;
                    updateNotificationAndSession();
                    broadcastState();
                });
                return;
            }

            final String finalStreamUrl = streamUrl;
            final String finalUa = ua;
            SupabaseMusicRepo.get(getApplicationContext()).recordPlay(id);
            StandaloneClient.syncTasteProfile(getApplicationContext(), false);
            mainHandler.post(() -> {
                if (gen != playGen.get()) return;
                startStream(gen, id, fVid, fSrc, title, artist, showThumb, mood, finalStreamUrl, finalUa, false, false);
            });
        } catch (Throwable ignored) {}
    }

    private void startStream(
        long gen, String id, String videoId, String source, String title, String artist,
        String thumb, String mood, String url, String ua, boolean isOfflineFile, boolean isRetry
    ) {
        if (gen != playGen.get()) return;
        currentTrackId = id;
        currentVideoId = videoId;
        currentSource = source;
        currentTitle = title;
        currentArtist = artist;
        currentThumbUrl = thumb;
        currentMood = mood;
        currentStreamUrl = url;
        currentStreamUa = ua;
        currentIsOffline = isOfflineFile;
        isBuffering = true;
        isPlaying = false;
        pausedByFocusLoss = false;
        playbackStartedAtMs = 0L;
        if (!isRetry) {
            retriedCurrent = false;
            stallRecoveredCurrent = false;
        }

        startAsForeground();
        updateNotificationAndSession();
        broadcastState();

        releasePreloadedPlayer();
        failedPreloadTrackId = "";
        releasePlayer();
        try {
            requestFocus();
            final MediaPlayer mp = new MediaPlayer();
            mediaPlayer = mp;
            mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());

            if (isOfflineFile) {
                mp.setDataSource(url);
            } else {
                String finalUrl = (isRetry && url.contains("/api/stream/")) ? (url + "?retry=1") : url;
                Map<String, String> headers = new HashMap<>();
                headers.put("User-Agent", ua != null && !ua.isEmpty() ? ua : StandaloneClient.VISIONOS_UA);
                mp.setDataSource(getApplicationContext(), Uri.parse(finalUrl), headers);
            }

            mp.setOnPreparedListener(readyMp -> {
                if (gen != playGen.get() || readyMp != mediaPlayer) {
                    try { readyMp.release(); } catch (Throwable ignored) {}
                    return;
                }
                isBuffering = false;
                isPlaying = true;
                playbackStartedAtMs = System.currentTimeMillis();
                applyEffectiveVolume();
                readyMp.start();
                ensureTickerRunning();
                updateNotificationAndSession();
                broadcastState();
            });
            mp.setOnCompletionListener(doneMp -> {
                if (gen != playGen.get() || doneMp != mediaPlayer) return;
                isPlaying = false;
                playNextAsync(true);
            });
            mp.setOnErrorListener((errMp, what, extra) -> {
                if (gen != playGen.get() || errMp != mediaPlayer) return true;
                isBuffering = false;
                isPlaying = false;
                if (!retriedCurrent && !isOfflineFile && videoId != null && !videoId.isEmpty() && !"audius".equals(source)) {
                    retriedCurrent = true;
                    // Re-resolve a FRESH YouTube HLS URL instead of retrying a broken/expired URL!
                    scheduleFreshReload(gen, id, videoId, source, title, artist, thumb, mood);
                } else {
                    broadcastState();
                }
                return true;
            });
            mp.prepareAsync();
        } catch (Throwable t) {
            if (gen == playGen.get()) {
                isBuffering = false;
                isPlaying = false;
                broadcastState();
            }
        }
    }

    private void scheduleFreshReload(long gen, String id, String videoId, String source, String title, String artist, String thumb, String mood) {
        if (pendingRetryRunnable != null) mainHandler.removeCallbacks(pendingRetryRunnable);
        pendingRetryRunnable = () -> {
            if (gen != playGen.get()) return;
            worker.execute(() -> {
                if (gen != playGen.get()) return;
                String freshUrl = StandaloneClient.resolveYouTubeHlsAudioUrl(videoId);
                if (gen != playGen.get()) return;
                if (!freshUrl.isEmpty()) {
                    mainHandler.post(() -> {
                        if (gen == playGen.get()) {
                            startStream(gen, id, videoId, source, title, artist, thumb, mood, freshUrl, StandaloneClient.VISIONOS_UA, false, true);
                        }
                    });
                } else {
                    mainHandler.post(() -> {
                        if (gen == playGen.get()) {
                            isBuffering = false;
                            isPlaying = false;
                            broadcastState();
                        }
                    });
                }
            });
        };
        mainHandler.postDelayed(pendingRetryRunnable, 500);
    }

    /**
     * Watchdog against Bug 2: if a promoted preloaded track (or stream) sits in PLAYING state
     * at position <= 50ms for > 3.5s, automatically recover once with a fresh YouTube HLS URL.
     */
    private void checkStallWatchdog() {
        if (currentIsOffline || stallRecoveredCurrent || playbackStartedAtMs <= 0L) return;
        long elapsed = System.currentTimeMillis() - playbackStartedAtMs;
        if (elapsed >= 3_500L && safePosition() <= 50 && !currentVideoId.isEmpty() && !"audius".equals(currentSource)) {
            stallRecoveredCurrent = true;
            long gen = playGen.get();
            android.util.Log.w("LokalFM-Preload", "STALL_RECOVERY triggered for " + currentTitle + " (pos=0 after " + elapsed + "ms)");
            scheduleFreshReload(gen, currentTrackId, currentVideoId, currentSource, currentTitle, currentArtist, currentThumbUrl, currentMood);
        }
    }

    private void pausePlayback() {
        if (mediaPlayer != null && isPlaying) {
            try { mediaPlayer.pause(); } catch (Throwable ignored) {}
        }
        isPlaying = false;
        updateNotificationAndSession();
        broadcastState();
    }

    @SuppressWarnings("deprecation")
    private void requestFocus() {
        if (audioManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (audioFocusRequest == null) {
                AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
                audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build();
            }
            audioManager.requestAudioFocus(audioFocusRequest);
        } else {
            audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
    }

    @SuppressWarnings("deprecation")
    private void abandonFocus() {
        if (audioManager == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (audioFocusRequest != null) audioManager.abandonAudioFocusRequest(audioFocusRequest);
        } else {
            audioManager.abandonAudioFocus(focusListener);
        }
    }

    private void resumePlayback() {
        if (mediaPlayer != null && !isPlaying && !isBuffering) {
            try {
                requestFocus();
                applyEffectiveVolume();
                mediaPlayer.start();
                isPlaying = true;
                ensureTickerRunning();
                updateNotificationAndSession();
                broadcastState();
            } catch (Throwable ignored) {}
        } else if (!currentStreamUrl.isEmpty() && !isBuffering) {
            long gen = beginNewPlaybackGeneration();
            startStream(gen, currentTrackId, currentVideoId, currentSource, currentTitle, currentArtist, currentThumbUrl, currentMood, currentStreamUrl, currentStreamUa, currentIsOffline, false);
        }
    }

    private void seekToMs(int posMs) {
        if (mediaPlayer != null && !isBuffering) {
            try {
                mediaPlayer.seekTo(Math.max(0, posMs));
                if (isPlaying) maybeTriggerNextPreload();
                updateNotificationAndSession();
                broadcastState();
            } catch (Throwable ignored) {}
        }
    }

    private int safeDuration() {
        try { return (mediaPlayer != null && !isBuffering) ? Math.max(0, mediaPlayer.getDuration()) : 0; }
        catch (Throwable ignored) { return 0; }
    }

    private int safePosition() {
        try { return (mediaPlayer != null && !isBuffering) ? Math.max(0, mediaPlayer.getCurrentPosition()) : 0; }
        catch (Throwable ignored) { return 0; }
    }

    private void startAsForeground() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, n);
        }
        inForeground = true;
    }

    private Notification buildNotification() {
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent openPi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), piFlags);
        PendingIntent prevPi = PendingIntent.getService(this, 1, new Intent(this, MusicPlaybackService.class).setAction(ACTION_PREV), piFlags);
        PendingIntent togglePi = PendingIntent.getService(this, 2, new Intent(this, MusicPlaybackService.class).setAction(ACTION_TOGGLE), piFlags);
        PendingIntent nextPi = PendingIntent.getService(this, 3, new Intent(this, MusicPlaybackService.class).setAction(ACTION_NEXT), piFlags);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);

        return b.setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(currentTitle)
            .setContentText(isBuffering ? "Memuat audio..." : currentArtist)
            .setContentIntent(openPi)
            .setOngoing(isPlaying || isBuffering)
            .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_previous, "Prev", prevPi).build())
            .addAction(new Notification.Action.Builder(
                isPlaying ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                isPlaying ? "Pause" : "Play", togglePi).build())
            .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_next, "Next", nextPi).build())
            .setStyle(new Notification.MediaStyle()
                .setMediaSession(mediaSession.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2))
            .build();
    }

    private void updateNotificationAndSession() {
        if (mediaSession != null) {
            mediaSession.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, currentTitle)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, currentArtist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, safeDuration())
                .build());
            int state = isBuffering ? PlaybackState.STATE_BUFFERING
                : (isPlaying ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED);
            mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    | PlaybackState.ACTION_SEEK_TO)
                .setState(state, safePosition(), isPlaying ? 1.0f : 0f)
                .build());
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && !currentTrackId.isEmpty()) nm.notify(NOTIF_ID, buildNotification());
    }

    private void broadcastState() {
        Intent i = new Intent(ACTION_BROADCAST_STATE);
        i.setPackage(getPackageName());
        i.putExtra("trackId", currentTrackId);
        i.putExtra("title", currentTitle);
        i.putExtra("artist", currentArtist);
        i.putExtra("thumbUrl", currentThumbUrl);
        i.putExtra("isPlaying", isPlaying);
        i.putExtra("isBuffering", isBuffering);
        i.putExtra("positionMs", safePosition());
        i.putExtra("durationMs", safeDuration());
        i.putExtra("sleepMode", sleepMode);
        i.putExtra("sleepRemainingSec", sleepRemainingSec);
        i.putExtra("nextPreloaded", nextPlayerReady);
        i.putExtra("preloadedTitle", nextPlayerReady ? preloadedTitle : "");
        sendBroadcast(i);
    }

    private void maybeRefillSmartPoolAsync() {
        if (!RustBridge.isLoaded() || smartRefillInFlight) return;
        try {
            String qJson = RustBridge.getQueueJson();
            if (qJson == null || !qJson.contains("\"needsSmartRefill\":true")) return;
        } catch (Throwable ignored) {
            return;
        }
        smartRefillInFlight = true;
        final String sTitle = currentTitle;
        final String sArtist = currentArtist;
        final String sMood = currentMood;
        preloadWorker.execute(() -> {
            try {
                int added = StandaloneClient.refillSmartShuffleTracks(
                    getApplicationContext(), sTitle, sArtist, sMood
                );
                if (added > 0) {
                    android.util.Log.i("LokalFM-SmartAI", "Refilled smart pool +" + added + " tracks for " + sArtist + " (" + sMood + ")");
                    mainHandler.post(this::broadcastState);
                }
            } catch (Throwable ignored) {
            } finally {
                smartRefillInFlight = false;
            }
        });
    }

    private void maybeTriggerNextPreload() {
        if (!RustBridge.isLoaded() || preloadInFlight) return;
        int dur = safeDuration();
        int pos = safePosition();
        if (dur <= 0) return;
        int rem = dur - pos;

        // Expire any prepared HLS MediaPlayer older than 45s so TCP/HLS session never goes stale!
        if (nextPlayerReady && !preloadedIsOffline && (System.currentTimeMillis() - preloadedReadyAtMs) > 45_000L) {
            if (nextMediaPlayer != null) {
                MediaPlayer old = nextMediaPlayer;
                nextMediaPlayer = null;
                try { old.release(); } catch (Throwable ignored) {}
            }
            nextPlayerReady = false;
            preloadedReadyAtMs = 0L;
        }

        if (nextPlayerReady) return;

        // Stage 2: If Stage-1 URL is already cached and <= 22s remain (or short track), spin up fresh nextMediaPlayer now!
        if (nextUrlCached && !preloadedStreamUrl.isEmpty() && (rem <= 22_000 || (dur < 28_000 && pos >= 4_000))) {
            final long myGen = preloadGen;
            preloadInFlight = true;
            preparePreloadedPlayer(
                myGen, preloadedTrackId, preloadedVideoId, preloadedSource, preloadedTitle,
                preloadedArtist, preloadedThumbUrl, preloadedMood, preloadedStreamUrl,
                preloadedStreamUa, preloadedIsOffline
            );
            return;
        }

        if (nextUrlCached) return; // URL ready; waiting until <= 22s before track end to prepare fresh MediaPlayer

        // Stage 1: After 6s of smooth playback (or <= 25s remaining), resolve & cache next track URL without holding an idle socket
        if (pos < 6_000 && rem > 25_000) return;

        final long myGen = preloadGen;
        final boolean shouldPrepareImmediately = (rem <= 22_000 || (dur < 28_000 && pos >= 4_000));
        preloadInFlight = true;
        preloadWorker.execute(() -> {
            try {
                if (myGen != preloadGen || !RustBridge.isLoaded()) {
                    preloadInFlight = false;
                    return;
                }
                String peekJson = RustBridge.peekNextTrack();
                if (peekJson == null || peekJson.length() < 5) {
                    preloadInFlight = false;
                    return;
                }
                JSONObject obj = new JSONObject(peekJson);
                JSONObject track = obj.optJSONObject("track");
                String streamUrl = obj.optString("streamUrl", "");
                if (track == null) {
                    preloadInFlight = false;
                    return;
                }
                String id = track.optString("id", "");
                if (id.isEmpty() || id.equals(failedPreloadTrackId)) {
                    preloadInFlight = false;
                    return;
                }
                String title = track.optString("title", "Untitled");
                String artist = track.optString("artist", "Unknown Artist");
                String thumb = track.optString("thumbnailUrl", "");
                String mood = track.optString("mood", "");
                String source = track.optString("source", "youtube");
                String videoId = track.optString("videoId", "");
                if (videoId.isEmpty() && id.startsWith("yt:")) videoId = id.substring(3);
                if (thumb.isEmpty() && !videoId.isEmpty()) {
                    thumb = "https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg";
                }

                // Offline-first preload!
                String offlinePath = OfflineManager.get(getApplicationContext()).getOfflineAudioPath(id);
                boolean isOff = !offlinePath.isEmpty();
                String ua = StandaloneClient.VISIONOS_UA;
                if (isOff) {
                    streamUrl = offlinePath;
                    ua = "";
                } else {
                    if (streamUrl.contains("/api/stream/")) {
                        String pcBase = streamUrl.substring(0, streamUrl.indexOf("/api/stream/"));
                        if (!StandaloneClient.isPcServerAlive(pcBase)) {
                            streamUrl = "";
                        } else {
                            ua = "LokalFM-Android-Rust/3.0";
                        }
                    }
                    if (streamUrl.isEmpty() && !videoId.isEmpty() && !"audius".equals(source)) {
                        streamUrl = StandaloneClient.resolveYouTubeHlsAudioUrl(videoId);
                        ua = StandaloneClient.VISIONOS_UA;
                    }
                }

                if (streamUrl.isEmpty() || myGen != preloadGen) {
                    if (streamUrl.isEmpty()) failedPreloadTrackId = id;
                    preloadInFlight = false;
                    return;
                }

                preloadedTrackId = id;
                preloadedVideoId = videoId;
                preloadedSource = source;
                preloadedTitle = title;
                preloadedArtist = artist;
                preloadedThumbUrl = thumb;
                preloadedMood = mood;
                preloadedStreamUrl = streamUrl;
                preloadedStreamUa = ua;
                preloadedIsOffline = isOff;
                nextUrlCached = true;
                android.util.Log.i("LokalFM-Preload", "STAGE1_URL_CACHED next track: " + title + " (" + id + ") offline=" + isOff);

                if (shouldPrepareImmediately || isOff) {
                    final String fThumb = thumb, fUrl = streamUrl, fUa = ua, fVid = videoId, fSrc = source;
                    final boolean fOff = isOff;
                    mainHandler.post(() -> preparePreloadedPlayer(myGen, id, fVid, fSrc, title, artist, fThumb, mood, fUrl, fUa, fOff));
                } else {
                    preloadInFlight = false;
                }
            } catch (Throwable ignored) {
                preloadInFlight = false;
            }
        });
    }

    private void preparePreloadedPlayer(
        long gen, String id, String videoId, String source, String title, String artist,
        String thumb, String mood, String url, String ua, boolean isOff
    ) {
        if (gen != preloadGen) {
            preloadInFlight = false;
            return;
        }
        try {
            if (nextMediaPlayer != null) {
                try { nextMediaPlayer.release(); } catch (Throwable ignored) {}
                nextMediaPlayer = null;
            }
            MediaPlayer np = new MediaPlayer();
            np.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            np.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());
            if (isOff) {
                np.setDataSource(url);
            } else {
                Map<String, String> headers = new HashMap<>();
                headers.put("User-Agent", ua != null && !ua.isEmpty() ? ua : StandaloneClient.VISIONOS_UA);
                np.setDataSource(getApplicationContext(), Uri.parse(url), headers);
            }
            np.setOnPreparedListener(mp -> {
                if (gen != preloadGen || mp != nextMediaPlayer) {
                    try { mp.release(); } catch (Throwable ignored) {}
                    return;
                }
                preloadedTrackId = id;
                preloadedVideoId = videoId;
                preloadedSource = source;
                preloadedTitle = title;
                preloadedArtist = artist;
                preloadedThumbUrl = thumb;
                preloadedMood = mood;
                preloadedStreamUrl = url;
                preloadedStreamUa = ua;
                preloadedIsOffline = isOff;
                preloadedReadyAtMs = System.currentTimeMillis();
                nextPlayerReady = true;
                preloadInFlight = false;
                android.util.Log.i("LokalFM-Preload", "READY preloaded next track: " + title + " (" + id + ")");
                broadcastState();
            });
            np.setOnErrorListener((mp, what, extra) -> {
                if (mp == nextMediaPlayer) {
                    nextPlayerReady = false;
                    preloadInFlight = false;
                    preloadedReadyAtMs = 0L;
                    failedPreloadTrackId = id;
                    try { mp.release(); } catch (Throwable ignored) {}
                    nextMediaPlayer = null;
                }
                return true;
            });
            nextMediaPlayer = np;
            np.prepareAsync();
        } catch (Throwable t) {
            preloadInFlight = false;
            nextPlayerReady = false;
            failedPreloadTrackId = id;
        }
    }

    private boolean promotePreloadedPlayer(String expectedTrackId, long gen) {
        if (gen != playGen.get() || !nextPlayerReady || nextMediaPlayer == null || !expectedTrackId.equals(preloadedTrackId)) {
            return false;
        }
        MediaPlayer promoted = nextMediaPlayer;
        String id = preloadedTrackId;
        String vid = preloadedVideoId;
        String src = preloadedSource;
        String title = preloadedTitle;
        String artist = preloadedArtist;
        String thumb = preloadedThumbUrl;
        String mood = preloadedMood;
        String url = preloadedStreamUrl;
        String ua = preloadedStreamUa;
        boolean isOff = preloadedIsOffline;

        nextMediaPlayer = null;
        nextPlayerReady = false;
        nextUrlCached = false;
        preloadInFlight = false;
        preloadedReadyAtMs = 0L;
        preloadedTrackId = "";
        failedPreloadTrackId = "";
        preloadGen++;

        releasePlayer();
        mediaPlayer = promoted;
        currentTrackId = id;
        currentVideoId = vid;
        currentSource = src;
        currentTitle = title;
        currentArtist = artist;
        currentThumbUrl = thumb;
        currentMood = mood;
        currentStreamUrl = url;
        currentStreamUa = ua;
        currentIsOffline = isOff;
        isBuffering = false;
        isPlaying = true;
        pausedByFocusLoss = false;
        retriedCurrent = false;
        stallRecoveredCurrent = false;
        playbackStartedAtMs = System.currentTimeMillis();

        try {
            requestFocus();
            promoted.setOnCompletionListener(doneMp -> {
                if (gen != playGen.get() || doneMp != mediaPlayer) return;
                isPlaying = false;
                playNextAsync(true);
            });
            promoted.setOnErrorListener((errMp, what, extra) -> {
                if (gen != playGen.get() || errMp != mediaPlayer) return true;
                isBuffering = false;
                isPlaying = false;
                if (!retriedCurrent && !isOff && vid != null && !vid.isEmpty() && !"audius".equals(src)) {
                    retriedCurrent = true;
                    scheduleFreshReload(gen, id, vid, src, title, artist, thumb, mood);
                } else {
                    broadcastState();
                }
                return true;
            });
            applyEffectiveVolume();
            promoted.start();
            android.util.Log.i("LokalFM-Preload", "INSTANT_SWAP played preloaded track: " + title + " (" + id + ")");
            startAsForeground();
            ensureTickerRunning();
            updateNotificationAndSession();
            broadcastState();
            return true;
        } catch (Throwable t) {
            releasePlayer();
            isPlaying = false;
            return false;
        }
    }

    private void releasePreloadedPlayer() {
        preloadGen++;
        preloadInFlight = false;
        nextUrlCached = false;
        nextPlayerReady = false;
        preloadedReadyAtMs = 0L;
        preloadedTrackId = "";
        preloadedVideoId = "";
        preloadedTitle = "";
        preloadedArtist = "";
        preloadedThumbUrl = "";
        preloadedMood = "";
        preloadedStreamUrl = "";
        preloadedIsOffline = false;
        if (nextMediaPlayer != null) {
            MediaPlayer np = nextMediaPlayer;
            nextMediaPlayer = null;
            try { np.release(); } catch (Throwable ignored) {}
        }
    }

    private void releasePlayer() {
        if (mediaPlayer != null) {
            try { mediaPlayer.stop(); } catch (Throwable ignored) {}
            try { mediaPlayer.release(); } catch (Throwable ignored) {}
            mediaPlayer = null;
        }
    }

    @Override
    public void onDestroy() {
        mainHandler.removeCallbacks(ticker);
        tickerRunning = false;
        inForeground = false;
        try { unregisterReceiver(noisyReceiver); } catch (Throwable ignored) {}
        abandonFocus();
        releasePreloadedPlayer();
        releasePlayer();
        if (mediaSession != null) mediaSession.release();
        preloadWorker.shutdownNow();
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
