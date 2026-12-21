package id.lokalfm.app;

public final class RustBridge {
    private static volatile boolean loaded = false;
    private static volatile String loadError = "";

    static {
        try {
            System.loadLibrary("lokalfm_core");
            loaded = true;
        } catch (Throwable t) {
            loaded = false;
            loadError = t.getMessage() != null ? t.getMessage() : t.toString();
        }
    }

    public static boolean isLoaded() { return loaded; }
    public static String getLoadError() { return loadError; }

    public static native void initServer(String url);
    public static native int ingestUserHistoryJson(String rawJson, long nowMs);
    public static native int ingestSearchHistoryJson(String rawJson);
    public static native int feedSmartPoolJson(String rawJson);
    public static native String ingestTracksJson(String rawJson, String sort, String year);
    public static native String ingestAudiusJson(String rawJson, String host, String sort, String year);
    public static native int appendAutoplayJson(String rawJson, boolean isAudius, String host);
    public static native String playFromLastList(int index);
    public static native String nextTrack(boolean fromAutoEnd);
    public static native String peekNextTrack();
    public static native String prevTrack();
    public static native boolean addLastTrackToQueue(int index, boolean playNext);
    public static native String getQueueJson();
    public static native String jumpQueue(int index);
    public static native void setSleepTimer(int minutes, boolean endOfTrack, long nowMs);
    public static native String tickSleepJson(long nowMs);
    public static native String ingestLyrics(String syncedLrc, String plain);
    public static native int activeLyricIndex(long positionMs);
    public static native void setAutoplay(boolean enabled);
    public static native boolean isAutoplayEnabled();
    public static native boolean moveQueueItem(int from, int to);
    public static native boolean promoteQueueItem(int index);
    public static native boolean removeQueueItem(int index);
    public static native int clearUpcomingQueue();
    public static native String getQueueTracksJson();
    public static native boolean toggleShuffle();
    public static native String cycleShuffleMode();
    public static native String setShuffleMode(String mode);
    public static native int reshuffleSmartQueue(long seedMs);
    public static native String cycleRepeat();
}
