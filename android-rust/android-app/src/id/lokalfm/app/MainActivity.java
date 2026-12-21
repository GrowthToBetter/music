package id.lokalfm.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 100% Native Android UI (zero WebView, zero emojis, zero Unicode chrome) backed by Rust Core.
 * - Custom Canvas vector icons (VectorIcons) + purposeful live EqualizerView during active playback
 * - Deliberate radius hierarchy (6dp covers, 8dp controls/chips, 10dp cards, full circle primary play CTA)
 * - Swipe gestures on BOTH Tracks (right = Add to Queue, left = Remove from Playlist / Play Next)
 *   and Queue (right = Play Next, left = Remove, drag handle = reorder)
 */
public class MainActivity extends Activity {
    // Disciplined Acoustic-Studio Dark Palette (neutrals + 1 emerald accent + semantic destructive red)
    private static final int BG_CANVAS = Color.parseColor("#101010");
    private static final int BG_SURFACE = Color.parseColor("#181818");
    private static final int BG_PANEL = Color.parseColor("#1E1E1E");
    private static final int BG_CARD = Color.parseColor("#242424");
    private static final int BG_MINI = Color.parseColor("#222222");
    private static final int BG_EMERALD_MUTED = Color.parseColor("#193424");
    private static final int BORDER_SUBTLE = Color.parseColor("#2E2E2E");
    private static final int FG_PRIMARY = Color.parseColor("#F5F5F5");
    private static final int FG_SECONDARY = Color.parseColor("#A8A8A8");
    private static final int FG_MUTED = Color.parseColor("#737373");
    private static final int ACCENT = Color.parseColor("#1DB954");
    private static final int SWIPE_ADD_BG = Color.parseColor("#14532D");
    private static final int SWIPE_NEXT_BG = Color.parseColor("#1E3A2F");
    private static final int SWIPE_DEL_BG = Color.parseColor("#7F1D1D");

    private static final String[] SORT_LABELS = {"Selera + Trend", "Trend Global", "Terbaru", "Terlama", "Judul A-Z", "Durasi"};
    private static final String[] SORT_VALUES = {"trend", "global_trend", "year_desc", "year_asc", "title", "duration"};
    private static final String[] YEAR_LABELS = {"Semua", "2025-2026", "2020-2024", "2010-an", "2000-an", "Klasik"};
    private static final String[] YEAR_VALUES = {"all", "2025-2026", "2020-2024", "2010s", "2000s", "classic"};

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService downloadIo = Executors.newSingleThreadExecutor();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private String pcServerUrl = "http://192.168.1.7:3456";
    private String supabaseDbUrl = "";
    private boolean standaloneOnly = true;

    private String currentTab = "home"; // home | search | library | queue | artist | album
    private String prevTabBeforeArtist = "home";
    private String currentMood = "Untuk Kamu";
    private String currentLibMode = "playlists"; // playlists | offline | liked | all | recent | playlist_detail
    private String activePlaylistId = "";
    private String activePlaylistName = "";
    private String activePlaylistCover = "";
    private boolean activePlaylistIsSystem = false;
    private boolean activePlaylistOfflineOnly = false;
    private String activePlaylistRawTracksJson = "[]";
    private volatile boolean offlineDownloadBusy = false;

    private String activeArtistBrowseId = "";
    private String activeArtistName = "";
    private String activeAlbumBrowseId = "";
    private String activeAlbumTitle = "";
    private String activeAlbumCover = "";
    private String activeAlbumRawTracksJson = "[]";

    private String currentSort = "trend";
    private String currentYear = "all";
    private boolean filterExpanded = false;

    private String activeTrackId = "";
    private String activeTrackTitle = "Belum ada lagu";
    private String activeTrackArtist = "Pilih lagu untuk mulai";
    private String activeTrackThumb = "";
    private boolean activeTrackPlaying = false;
    private boolean activeTrackBuffering = false;
    private String loadedLyricsTrackId = "";
    private String lastWindowsApp = "";
    private boolean autoplayOn = true;
    private String shuffleMode = "off"; // off | normal | smart_ai
    private String repeatMode = "off";
    private boolean userSeeking = false;
    private boolean nowPlayingVisible = false;
    private boolean showingLyricsInSheet = false;
    private String activeSleepMode = "off";
    private int touchSlopPx = 16;

    private final List<TrackRow> visibleTracks = new ArrayList<>();
    private final List<PlaylistRow> libraryPlaylists = new ArrayList<>();
    private final List<QueueRow> queueRows = new ArrayList<>();
    private final List<String> lyricLines = new ArrayList<>();
    private final List<Long> lyricTimesMs = new ArrayList<>();
    private int activeLyricIdx = -1;

    // Main screen containers
    private FrameLayout rootFrame;
    private LinearLayout mainContainer;
    private TextView headerTitle, subtitleStatus;
    private LinearLayout searchBarWrap, searchArtistsWrap, searchArtistsStrip, moodScrollWrap, libraryChipsWrap, playlistDetailBar, queueHeaderWrap, filterRowWrap;
    private LinearLayout artistHeaderWrap, artistAlbumsSection, artistAlbumsStrip, albumHeaderWrap;
    private ImageView artistAvatarView, albumCoverView, playlistOfflineIcon, albumOfflineIcon;
    private TextView artistNameView, artistSubView, albumTitleView, albumArtistView, playlistOfflineTxt, albumOfflineTxt;
    private LinearLayout btnPlaylistOffline, btnAlbumOffline, btnQueueSmartAi;
    private FrameLayout btnPlaylistMore;
    private ImageView queueSmartAiIcon;
    private TextView queueSmartAiTxt, queueStatusHint;
    private LinearLayout filterPanelCard, sortChipsStrip, yearChipsStrip;
    private EditText searchInput;
    private LinearLayout moodStrip, libChipsStrip;
    private TextView playlistDetailTitle, filterSummaryText, sleepBadgeTop, filterToggleLabel, accountBadgeTop;
    private ImageView sleepIconTop, filterToggleIcon, filterChevronIcon, accountIconTop;
    private LinearLayout btnSleepTop, btnFilterToggle, btnAccountTop;
    private Button btnResetFilter;
    private ListView mainList;

    // Proper Empty / Loading / Error State View (R-27)
    private LinearLayout stateBox;
    private ImageView stateIcon;
    private TextView stateTitle, stateDesc;
    private Button stateActionBtn;

    // Floating Mini Player views
    private LinearLayout miniPlayerCard;
    private ImageView miniArt, miniPlayIcon;
    private EqualizerView miniEq;
    private TextView miniTitle, miniArtist;
    private ProgressBar miniProgress;

    // Bottom Navigation tabs
    private ImageView navHomeIcon, navSearchIcon, navLibraryIcon, navQueueIcon;
    private TextView navHomeTxt, navSearchTxt, navLibraryTxt, navQueueTxt;

    // Fullscreen Now Playing Sheet views
    private LinearLayout nowPlayingSheet, npArtContainer, npSleepBtn;
    private ImageView npArt, npPlayIcon, npShuffleIcon, npRepeatIcon, npSleepIcon, npLyricsIcon;
    private TextView npTitle, npArtist, npElapsed, npTotal, npLyricsToggleHint, npSleepTxt, npLyricsTxt, npShuffleBadge;
    private SeekBar npSeek;
    private Button npAutoplayBtn;
    private LinearLayout npLyricsBtn;
    private ListView npLyricsList;

    private TrackListAdapter trackAdapter;
    private PlaylistListAdapter playlistAdapter;
    private QueueListAdapter queueAdapter;
    private LyricListAdapter lyricAdapter;

    private final Runnable pcWindowsPoller = new Runnable() {
        @Override
        public void run() {
            if (standaloneOnly || isFinishing() || isDestroyed()) return;
            io.execute(() -> {
                String appName = StandaloneClient.fetchWindowsActiveApp(pcServerUrl);
                if (!appName.isEmpty() && !appName.equals(lastWindowsApp)) {
                    lastWindowsApp = appName;
                    uiSafe(() -> setSubtitle("PC Sync · Windows aktif: " + appName));
                }
            });
            uiHandler.postDelayed(this, 8000);
        }
    };

    private final BroadcastReceiver playerReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String tid = intent.getStringExtra("trackId");
            String title = intent.getStringExtra("title");
            String artist = intent.getStringExtra("artist");
            String thumb = intent.getStringExtra("thumbUrl");
            boolean playing = intent.getBooleanExtra("isPlaying", false);
            boolean buffering = intent.getBooleanExtra("isBuffering", false);
            int posMs = intent.getIntExtra("positionMs", 0);
            int durMs = intent.getIntExtra("durationMs", 0);
            String sleepMode = intent.getStringExtra("sleepMode");
            long sleepSec = intent.getLongExtra("sleepRemainingSec", 0);

            boolean playStateChanged = (playing != activeTrackPlaying) || (buffering != activeTrackBuffering);
            activeTrackPlaying = playing;
            activeTrackBuffering = buffering;

            boolean trackChanged = (tid != null && !tid.isEmpty() && !tid.equals(activeTrackId));
            if (trackChanged) {
                activeTrackId = tid;
                activeTrackTitle = title != null ? title : "";
                activeTrackArtist = artist != null ? artist : "";
                activeTrackThumb = thumb != null ? thumb : "";
                ArtworkLoader.load(miniArt, activeTrackThumb, dp(48));
                ArtworkLoader.load(npArt, activeTrackThumb, dp(260));
                if ("queue".equals(currentTab)) refreshQueueAsync();
                if (showingLyricsInSheet) loadLyricsAsync(tid, activeTrackTitle, activeTrackArtist);
            } else if (thumb != null && !thumb.isEmpty() && !thumb.equals(activeTrackThumb)) {
                activeTrackThumb = thumb;
                ArtworkLoader.load(miniArt, activeTrackThumb, dp(48));
                ArtworkLoader.load(npArt, activeTrackThumb, dp(260));
            }
            if (trackChanged || playStateChanged) {
                trackAdapter.notifyDataSetChanged();
                if ("queue".equals(currentTab)) queueAdapter.notifyDataSetChanged();
            }

            if (tid != null && !tid.isEmpty()) miniPlayerCard.setVisibility(View.VISIBLE);

            String showTitle = (title != null && !title.isEmpty()) ? title : activeTrackTitle;
            String showArtist = buffering ? "Memuat stream audio..." : ((artist != null && !artist.isEmpty()) ? artist : activeTrackArtist);

            miniTitle.setText(showTitle);
            miniArtist.setText(showArtist);
            miniEq.setVisibility((playing || buffering) ? View.VISIBLE : View.GONE);
            miniEq.setPlaying(playing);
            miniPlayIcon.setImageDrawable(VectorIcons.make(
                playing ? VectorIcons.Kind.PAUSE : VectorIcons.Kind.PLAY, FG_PRIMARY, dp(20)
            ));

            npTitle.setText(showTitle);
            npArtist.setText(showArtist);
            npPlayIcon.setImageDrawable(VectorIcons.make(
                playing ? VectorIcons.Kind.PAUSE : VectorIcons.Kind.PLAY, Color.BLACK, dp(26)
            ));
            npElapsed.setText(fmtMs(posMs));
            npTotal.setText(fmtMs(durMs));

            if (durMs > 0) {
                miniProgress.setMax(durMs);
                miniProgress.setProgress(posMs);
                if (!userSeeking) {
                    npSeek.setMax(durMs);
                    npSeek.setProgress(posMs);
                }
            }

            activeSleepMode = sleepMode != null ? sleepMode : "off";
            boolean sleepActive = ("countdown".equals(sleepMode) && sleepSec > 0) || "end_of_track".equals(sleepMode);
            int sleepTint = sleepActive ? ACCENT : FG_SECONDARY;
            sleepIconTop.setImageDrawable(VectorIcons.make(VectorIcons.Kind.MOON, sleepTint, dp(16)));
            npSleepIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.MOON, sleepTint, dp(16)));
            if ("countdown".equals(sleepMode) && sleepSec > 0) {
                String lbl = fmtMs((int) (sleepSec * 1000));
                sleepBadgeTop.setText(lbl);
                sleepBadgeTop.setVisibility(View.VISIBLE);
                npSleepTxt.setText(lbl);
                npSleepTxt.setTextColor(ACCENT);
            } else if ("end_of_track".equals(sleepMode)) {
                sleepBadgeTop.setText("Akhir");
                sleepBadgeTop.setVisibility(View.VISIBLE);
                npSleepTxt.setText("Akhir lagu");
                npSleepTxt.setTextColor(ACCENT);
            } else {
                sleepBadgeTop.setVisibility(View.GONE);
                npSleepTxt.setText("Sleep");
                npSleepTxt.setTextColor(FG_SECONDARY);
            }

            if (showingLyricsInSheet && !lyricLines.isEmpty() && RustBridge.isLoaded()) {
                int idx = RustBridge.activeLyricIndex(posMs);
                if (idx != activeLyricIdx) {
                    activeLyricIdx = idx;
                    lyricAdapter.notifyDataSetChanged();
                    if (idx >= 0) npLyricsList.smoothScrollToPosition(idx);
                }
            }
        }
    };

    private void uiSafe(Runnable r) {
        if (isFinishing() || isDestroyed()) return;
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed()) r.run();
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        touchSlopPx = ViewConfiguration.get(this).getScaledTouchSlop();
        prefs = getSharedPreferences("lokalfm_rust", MODE_PRIVATE);
        pcServerUrl = prefs.getString("server_url", "http://192.168.1.7:3456");
        supabaseDbUrl = prefs.getString("database_url", BuildSecrets.SUPABASE_DATABASE_URL);
        if (supabaseDbUrl == null || supabaseDbUrl.trim().isEmpty()) {
            supabaseDbUrl = BuildSecrets.SUPABASE_DATABASE_URL;
        }
        standaloneOnly = prefs.getBoolean("standalone_only", true);
        SupabaseMusicRepo.get(getApplicationContext());

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 101);
        }

        buildUi();

        if (!RustBridge.isLoaded()) {
            showState(VectorIcons.Kind.MUSIC_NOTE, "Engine Rust tidak termuat", RustBridge.getLoadError(), null, null);
            return;
        }

        RustBridge.initServer(pcServerUrl);
        RustBridge.setAutoplay(autoplayOn);
        updateAccountButtonUi();
        io.execute(() -> {
            SupabaseMusicRepo.get(getApplicationContext()).verifyCachedSession();
            uiSafe(this::updateAccountButtonUi);
        });
        loadDiscoverAsync();
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter f = new IntentFilter(MusicPlaybackService.ACTION_BROADCAST_STATE);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(playerReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(playerReceiver, f);
        sendServiceAction(MusicPlaybackService.ACTION_REQUEST_STATE, null, 0, false);
        if (!standaloneOnly) {
            uiHandler.removeCallbacks(pcWindowsPoller);
            uiHandler.postDelayed(pcWindowsPoller, 3000);
        }
    }

    @Override
    protected void onStop() {
        uiHandler.removeCallbacks(pcWindowsPoller);
        try { unregisterReceiver(playerReceiver); } catch (Throwable ignored) {}
        super.onStop();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (nowPlayingVisible) {
            toggleNowPlayingSheet(false);
            return;
        }
        if ("album".equals(currentTab)) {
            if (!activeArtistName.isEmpty()) {
                openArtistPage(activeArtistName, activeArtistBrowseId);
            } else {
                switchTab(prevTabBeforeArtist);
            }
            return;
        }
        if ("artist".equals(currentTab)) {
            switchTab(prevTabBeforeArtist);
            return;
        }
        if ("library".equals(currentTab) && "playlist_detail".equals(currentLibMode)) {
            openLibraryMode(activePlaylistOfflineOnly ? "offline" : "playlists");
            return;
        }
        super.onBackPressed();
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private GradientDrawable box(int bg, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && searchInput != null) {
                imm.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void buildUi() {
        if (Build.VERSION.SDK_INT < 35) {
            getWindow().setStatusBarColor(BG_CANVAS);
            getWindow().setNavigationBarColor(BG_CANVAS);
        }

        DisplayMetrics dm = getResources().getDisplayMetrics();
        int screenWidthDp = (int) (dm.widthPixels / dm.density);
        int sidePadDp = screenWidthDp >= 720 ? 28 : 16;

        rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(BG_CANVAS);
        rootFrame.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootFrame.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                v.setPadding(
                    insets.getSystemWindowInsetLeft(),
                    insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),
                    insets.getSystemWindowInsetBottom()
                );
            }
            return insets;
        });

        mainContainer = new LinearLayout(this);
        mainContainer.setOrientation(LinearLayout.VERTICAL);
        mainContainer.setBackgroundColor(BG_CANVAS);
        mainContainer.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 1. Clean Top Header (crisp vector Moon & Settings buttons, 8dp architectural radius)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(sidePadDp), dp(14), dp(sidePadDp), dp(8));

        headerTitle = new TextView(this);
        headerTitle.setText("Untuk Kamu");
        headerTitle.setTextColor(FG_PRIMARY);
        headerTitle.setTextSize(22);
        headerTitle.setTypeface(Typeface.DEFAULT_BOLD);
        headerTitle.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnSleepTop = new LinearLayout(this);
        btnSleepTop.setOrientation(LinearLayout.HORIZONTAL);
        btnSleepTop.setGravity(Gravity.CENTER);
        btnSleepTop.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        btnSleepTop.setPadding(dp(10), 0, dp(10), 0);
        btnSleepTop.setMinimumWidth(dp(40));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        slp.rightMargin = dp(8);
        btnSleepTop.setLayoutParams(slp);
        btnSleepTop.setContentDescription("Sleep Timer");
        btnSleepTop.setOnClickListener(v -> showSleepDialog());

        sleepIconTop = new ImageView(this);
        sleepIconTop.setImageDrawable(VectorIcons.make(VectorIcons.Kind.MOON, FG_SECONDARY, dp(16)));
        sleepBadgeTop = new TextView(this);
        sleepBadgeTop.setTextColor(ACCENT);
        sleepBadgeTop.setTextSize(11);
        sleepBadgeTop.setTypeface(Typeface.DEFAULT_BOLD);
        sleepBadgeTop.setPadding(dp(5), 0, 0, 0);
        sleepBadgeTop.setVisibility(View.GONE);
        btnSleepTop.addView(sleepIconTop);
        btnSleepTop.addView(sleepBadgeTop);

        btnAccountTop = new LinearLayout(this);
        btnAccountTop.setOrientation(LinearLayout.HORIZONTAL);
        btnAccountTop.setGravity(Gravity.CENTER);
        btnAccountTop.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        btnAccountTop.setPadding(dp(10), 0, dp(10), 0);
        btnAccountTop.setMinimumWidth(dp(40));
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        alp.rightMargin = dp(8);
        btnAccountTop.setLayoutParams(alp);
        btnAccountTop.setContentDescription("Akun");
        btnAccountTop.setOnClickListener(v -> showAuthSheet());

        accountIconTop = new ImageView(this);
        accountIconTop.setImageDrawable(VectorIcons.make(VectorIcons.Kind.USER, FG_SECONDARY, dp(16)));
        accountBadgeTop = new TextView(this);
        accountBadgeTop.setTextColor(ACCENT);
        accountBadgeTop.setTextSize(11);
        accountBadgeTop.setTypeface(Typeface.DEFAULT_BOLD);
        accountBadgeTop.setMaxLines(1);
        accountBadgeTop.setPadding(dp(5), 0, 0, 0);
        accountBadgeTop.setVisibility(View.GONE);
        btnAccountTop.addView(accountIconTop);
        btnAccountTop.addView(accountBadgeTop);

        LinearLayout btnSettings = new LinearLayout(this);
        btnSettings.setGravity(Gravity.CENTER);
        btnSettings.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        btnSettings.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(38)));
        btnSettings.setContentDescription("Pengaturan");
        btnSettings.setOnClickListener(v -> showSettingsDialog());
        ImageView setIcon = new ImageView(this);
        setIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.SETTINGS, FG_PRIMARY, dp(17)));
        btnSettings.addView(setIcon);

        header.addView(headerTitle);
        header.addView(btnAccountTop);
        header.addView(btnSleepTop);
        header.addView(btnSettings);
        mainContainer.addView(header);

        // 2. Search Input (Cari tab)
        searchBarWrap = new LinearLayout(this);
        searchBarWrap.setOrientation(LinearLayout.HORIZONTAL);
        searchBarWrap.setGravity(Gravity.CENTER_VERTICAL);
        searchBarWrap.setPadding(dp(sidePadDp), dp(4), dp(sidePadDp), dp(10));
        searchBarWrap.setVisibility(View.GONE);

        searchInput = new EditText(this);
        searchInput.setHint("Cari lagu, artis, atau album...");
        searchInput.setHintTextColor(FG_MUTED);
        searchInput.setTextColor(FG_PRIMARY);
        searchInput.setTextSize(15);
        searchInput.setSingleLine(true);
        searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchInput.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        searchInput.setPadding(dp(14), dp(10), dp(14), dp(10));
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        sLp.rightMargin = dp(8);
        searchInput.setLayoutParams(sLp);
        searchInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                String q = searchInput.getText().toString().trim();
                hideKeyboard();
                if (!q.isEmpty()) searchAsync(q);
                return true;
            }
            return false;
        });

        LinearLayout btnGoSearch = new LinearLayout(this);
        btnGoSearch.setGravity(Gravity.CENTER);
        btnGoSearch.setBackground(box(ACCENT, 0, 8));
        btnGoSearch.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(46)));
        btnGoSearch.setContentDescription("Cari");
        ImageView goSearchIcon = new ImageView(this);
        goSearchIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.SEARCH, Color.BLACK, dp(18)));
        btnGoSearch.addView(goSearchIcon);
        btnGoSearch.setOnClickListener(v -> {
            String q = searchInput.getText().toString().trim();
            hideKeyboard();
            if (!q.isEmpty()) searchAsync(q);
        });

        searchBarWrap.addView(searchInput);
        searchBarWrap.addView(btnGoSearch);
        mainContainer.addView(searchBarWrap);

        // 3. Mood / Genre Strip (Home tab, crisp 8dp chips)
        moodScrollWrap = new LinearLayout(this);
        moodScrollWrap.setOrientation(LinearLayout.VERTICAL);
        HorizontalScrollView moodScroll = new HorizontalScrollView(this);
        moodScroll.setHorizontalScrollBarEnabled(false);
        moodScroll.setPadding(dp(sidePadDp), dp(4), dp(sidePadDp), dp(8));
        moodScroll.setClipToPadding(false);

        moodStrip = new LinearLayout(this);
        moodStrip.setOrientation(LinearLayout.HORIZONTAL);
        String[] moods = {"Untuk Kamu", "Trending", "Pop", "Indie", "Lo-Fi", "Coding", "K-Pop", "Game OST"};
        for (int i = 0; i < moods.length; i++) {
            final String m = moods[i];
            boolean active = m.equals(currentMood);
            Button chip = makeChip(m, active ? ACCENT : BG_SURFACE, active ? 0 : BORDER_SUBTLE, active ? Color.BLACK : FG_PRIMARY, 34);
            chip.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) chip.getLayoutParams();
            clp.leftMargin = (i == 0) ? 0 : dp(8);
            chip.setLayoutParams(clp);
            chip.setOnClickListener(v -> {
                currentMood = m;
                animateChipTap(chip);
                updateMoodChips();
                if (!"Untuk Kamu".equals(m) && !"Trending".equals(m)) {
                    io.execute(() -> StandaloneClient.recordSearchHabit(getApplicationContext(), m, m));
                }
                loadDiscoverAsync();
            });
            moodStrip.addView(chip);
        }
        moodScroll.addView(moodStrip);
        moodScrollWrap.addView(moodScroll);
        mainContainer.addView(moodScrollWrap);

        // 4. Library (Pustaka) Strip: Playlist | Offline | Lagu Disukai | Semua | Baru Diputar | [+] Buat
        libraryChipsWrap = new LinearLayout(this);
        libraryChipsWrap.setOrientation(LinearLayout.VERTICAL);
        libraryChipsWrap.setVisibility(View.GONE);
        HorizontalScrollView libScroll = new HorizontalScrollView(this);
        libScroll.setHorizontalScrollBarEnabled(false);
        libScroll.setPadding(dp(sidePadDp), dp(4), dp(sidePadDp), dp(8));
        libScroll.setClipToPadding(false);

        libChipsStrip = new LinearLayout(this);
        libChipsStrip.setOrientation(LinearLayout.HORIZONTAL);
        String[] libLabels = {"Playlist", "Offline", "Lagu Disukai", "Semua Lagu", "Baru Diputar"};
        String[] libModes = {"playlists", "offline", "liked", "all", "recent"};
        for (int i = 0; i < libLabels.length; i++) {
            final String mode = libModes[i];
            boolean active = mode.equals(currentLibMode);
            Button b = makeChip(libLabels[i], active ? ACCENT : BG_SURFACE, active ? 0 : BORDER_SUBTLE, active ? Color.BLACK : FG_PRIMARY, 34);
            b.setTag(mode);
            LinearLayout.LayoutParams blp = (LinearLayout.LayoutParams) b.getLayoutParams();
            blp.leftMargin = (i == 0) ? 0 : dp(8);
            b.setLayoutParams(blp);
            b.setOnClickListener(v -> {
                animateChipTap(b);
                openLibraryMode(mode);
            });
            libChipsStrip.addView(b);
        }

        LinearLayout btnCreatePl = makeIconTextButton(VectorIcons.Kind.PLUS, "Buat Playlist", BG_SURFACE, ACCENT, ACCENT, 34, 8);
        LinearLayout.LayoutParams crLp = (LinearLayout.LayoutParams) btnCreatePl.getLayoutParams();
        crLp.leftMargin = dp(8);
        btnCreatePl.setLayoutParams(crLp);
        btnCreatePl.setOnClickListener(v -> {
            animateChipTap(btnCreatePl);
            promptCreatePlaylist(null);
        });
        libChipsStrip.addView(btnCreatePl);

        libScroll.addView(libChipsStrip);
        libraryChipsWrap.addView(libScroll);
        mainContainer.addView(libraryChipsWrap);

        // 4b. Search Matched Artists Strip (shown above Search tracks when artists match!)
        searchArtistsWrap = new LinearLayout(this);
        searchArtistsWrap.setOrientation(LinearLayout.VERTICAL);
        searchArtistsWrap.setPadding(dp(sidePadDp), dp(2), dp(sidePadDp), dp(8));
        searchArtistsWrap.setVisibility(View.GONE);

        TextView saTitle = new TextView(this);
        saTitle.setText("ARTIS");
        saTitle.setTextColor(FG_MUTED);
        saTitle.setTextSize(10);
        saTitle.setTypeface(Typeface.DEFAULT_BOLD);
        saTitle.setLetterSpacing(0.08f);
        saTitle.setPadding(0, 0, 0, dp(6));
        searchArtistsWrap.addView(saTitle);

        HorizontalScrollView saScroll = new HorizontalScrollView(this);
        saScroll.setHorizontalScrollBarEnabled(false);
        searchArtistsStrip = new LinearLayout(this);
        searchArtistsStrip.setOrientation(LinearLayout.HORIZONTAL);
        saScroll.addView(searchArtistsStrip);
        searchArtistsWrap.addView(saScroll);
        mainContainer.addView(searchArtistsWrap);

        // 4c. Artist Profile Header & Album Shelf (Spotify-style Artist Explorer)
        artistHeaderWrap = new LinearLayout(this);
        artistHeaderWrap.setOrientation(LinearLayout.VERTICAL);
        artistHeaderWrap.setPadding(dp(sidePadDp), dp(4), dp(sidePadDp), dp(8));
        artistHeaderWrap.setVisibility(View.GONE);

        LinearLayout artTopRow = new LinearLayout(this);
        artTopRow.setOrientation(LinearLayout.HORIZONTAL);
        artTopRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout btnBackArtist = makeIconTextButton(VectorIcons.Kind.ARROW_BACK, "Kembali", BG_SURFACE, BORDER_SUBTLE, FG_PRIMARY, 34, 8);
        btnBackArtist.setOnClickListener(v -> switchTab(prevTabBeforeArtist));
        artTopRow.addView(btnBackArtist);

        View artSpacer = new View(this);
        artTopRow.addView(artSpacer, new LinearLayout.LayoutParams(0, 1, 1f));

        LinearLayout btnSmartArtist = makeIconTextButton(VectorIcons.Kind.SPARKLE, "Smart Shuffle", BG_EMERALD_MUTED, ACCENT, ACCENT, 34, 8);
        btnSmartArtist.setOnClickListener(v -> {
            if (visibleTracks.isEmpty()) return;
            shuffleMode = RustBridge.setShuffleMode("smart_ai");
            updateShuffleButtonUi();
            sendServiceAction(MusicPlaybackService.ACTION_PLAY_INDEX, "index", 0, true);
            Toast.makeText(this, "Smart Shuffle AI aktif untuk " + activeArtistName, Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams smLp = (LinearLayout.LayoutParams) btnSmartArtist.getLayoutParams();
        smLp.rightMargin = dp(8);
        btnSmartArtist.setLayoutParams(smLp);
        artTopRow.addView(btnSmartArtist);

        LinearLayout btnPlayArtist = makeIconTextButton(VectorIcons.Kind.PLAY, "Putar", ACCENT, 0, Color.BLACK, 34, 17);
        btnPlayArtist.setOnClickListener(v -> {
            if (!visibleTracks.isEmpty()) sendServiceAction(MusicPlaybackService.ACTION_PLAY_INDEX, "index", 0, true);
        });
        artTopRow.addView(btnPlayArtist);
        artistHeaderWrap.addView(artTopRow);

        LinearLayout artHero = new LinearLayout(this);
        artHero.setOrientation(LinearLayout.HORIZONTAL);
        artHero.setGravity(Gravity.CENTER_VERTICAL);
        artHero.setPadding(0, dp(10), 0, dp(8));

        artistAvatarView = new ImageView(this);
        artistAvatarView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        artistAvatarView.setBackground(box(BG_CARD, BORDER_SUBTLE, 32));
        ArtworkLoader.applyRoundedOutline(artistAvatarView, dp(32));
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(64), dp(64));
        avLp.rightMargin = dp(12);
        artHero.addView(artistAvatarView, avLp);

        LinearLayout artMetaCol = new LinearLayout(this);
        artMetaCol.setOrientation(LinearLayout.VERTICAL);
        artistNameView = new TextView(this);
        artistNameView.setTextColor(FG_PRIMARY);
        artistNameView.setTextSize(19);
        artistNameView.setTypeface(Typeface.DEFAULT_BOLD);
        artistNameView.setMaxLines(1);
        artistNameView.setEllipsize(TextUtils.TruncateAt.END);
        artistSubView = new TextView(this);
        artistSubView.setTextColor(FG_SECONDARY);
        artistSubView.setTextSize(12);
        artistSubView.setMaxLines(1);
        artistSubView.setEllipsize(TextUtils.TruncateAt.END);
        artMetaCol.addView(artistNameView);
        artMetaCol.addView(artistSubView);
        artHero.addView(artMetaCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        artistHeaderWrap.addView(artHero);

        artistAlbumsSection = new LinearLayout(this);
        artistAlbumsSection.setOrientation(LinearLayout.VERTICAL);
        artistAlbumsSection.setVisibility(View.GONE);
        TextView albLbl = new TextView(this);
        albLbl.setText("ALBUM & SINGLE");
        albLbl.setTextColor(FG_MUTED);
        albLbl.setTextSize(10);
        albLbl.setTypeface(Typeface.DEFAULT_BOLD);
        albLbl.setLetterSpacing(0.08f);
        albLbl.setPadding(0, dp(2), 0, dp(6));
        artistAlbumsSection.addView(albLbl);

        HorizontalScrollView albScroll = new HorizontalScrollView(this);
        albScroll.setHorizontalScrollBarEnabled(false);
        artistAlbumsStrip = new LinearLayout(this);
        artistAlbumsStrip.setOrientation(LinearLayout.HORIZONTAL);
        albScroll.addView(artistAlbumsStrip);
        artistAlbumsSection.addView(albScroll);
        artistHeaderWrap.addView(artistAlbumsSection);

        TextView songsLbl = new TextView(this);
        songsLbl.setText("LAGU POPULER");
        songsLbl.setTextColor(FG_MUTED);
        songsLbl.setTextSize(10);
        songsLbl.setTypeface(Typeface.DEFAULT_BOLD);
        songsLbl.setLetterSpacing(0.08f);
        songsLbl.setPadding(0, dp(8), 0, dp(2));
        artistHeaderWrap.addView(songsLbl);
        mainContainer.addView(artistHeaderWrap);

        // 4d. Album Detail Header
        albumHeaderWrap = new LinearLayout(this);
        albumHeaderWrap.setOrientation(LinearLayout.VERTICAL);
        albumHeaderWrap.setPadding(dp(sidePadDp), dp(4), dp(sidePadDp), dp(8));
        albumHeaderWrap.setVisibility(View.GONE);

        LinearLayout albTopRow = new LinearLayout(this);
        albTopRow.setOrientation(LinearLayout.HORIZONTAL);
        albTopRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout btnBackAlbum = makeIconTextButton(VectorIcons.Kind.ARROW_BACK, "Artis", BG_SURFACE, BORDER_SUBTLE, FG_PRIMARY, 34, 8);
        btnBackAlbum.setOnClickListener(v -> {
            if (!activeArtistName.isEmpty()) openArtistPage(activeArtistName, activeArtistBrowseId);
            else switchTab(prevTabBeforeArtist);
        });
        albTopRow.addView(btnBackAlbum);
        albTopRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        btnAlbumOffline = new LinearLayout(this);
        btnAlbumOffline.setOrientation(LinearLayout.HORIZONTAL);
        btnAlbumOffline.setGravity(Gravity.CENTER_VERTICAL);
        btnAlbumOffline.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        btnAlbumOffline.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams aofLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34));
        aofLp.rightMargin = dp(8);
        btnAlbumOffline.setLayoutParams(aofLp);
        albumOfflineIcon = new ImageView(this);
        albumOfflineIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.DOWNLOAD, FG_PRIMARY, dp(15)));
        albumOfflineTxt = new TextView(this);
        albumOfflineTxt.setText("Offline");
        albumOfflineTxt.setTextColor(FG_PRIMARY);
        albumOfflineTxt.setTextSize(12);
        albumOfflineTxt.setTypeface(Typeface.DEFAULT_BOLD);
        albumOfflineTxt.setPadding(dp(6), 0, 0, 0);
        btnAlbumOffline.addView(albumOfflineIcon);
        btnAlbumOffline.addView(albumOfflineTxt);
        btnAlbumOffline.setOnClickListener(v -> handleOfflineToggle("alb:" + activeAlbumBrowseId, activeAlbumTitle, activeAlbumCover, activeAlbumRawTracksJson, true));
        albTopRow.addView(btnAlbumOffline);

        LinearLayout btnPlayAlbum = makeIconTextButton(VectorIcons.Kind.PLAY, "Putar Album", ACCENT, 0, Color.BLACK, 34, 17);
        btnPlayAlbum.setOnClickListener(v -> {
            if (!visibleTracks.isEmpty()) sendServiceAction(MusicPlaybackService.ACTION_PLAY_INDEX, "index", 0, true);
        });
        albTopRow.addView(btnPlayAlbum);
        albumHeaderWrap.addView(albTopRow);

        LinearLayout albHero = new LinearLayout(this);
        albHero.setOrientation(LinearLayout.HORIZONTAL);
        albHero.setGravity(Gravity.CENTER_VERTICAL);
        albHero.setPadding(0, dp(10), 0, dp(4));

        albumCoverView = new ImageView(this);
        albumCoverView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        albumCoverView.setBackground(box(BG_CARD, BORDER_SUBTLE, 6));
        ArtworkLoader.applyRoundedOutline(albumCoverView, dp(6));
        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(dp(64), dp(64));
        acLp.rightMargin = dp(12);
        albHero.addView(albumCoverView, acLp);

        LinearLayout albMeta = new LinearLayout(this);
        albMeta.setOrientation(LinearLayout.VERTICAL);
        albumTitleView = new TextView(this);
        albumTitleView.setTextColor(FG_PRIMARY);
        albumTitleView.setTextSize(17);
        albumTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        albumTitleView.setMaxLines(2);
        albumTitleView.setEllipsize(TextUtils.TruncateAt.END);
        albumArtistView = new TextView(this);
        albumArtistView.setTextColor(ACCENT);
        albumArtistView.setTextSize(13);
        albumArtistView.setTypeface(Typeface.DEFAULT_BOLD);
        albumArtistView.setOnClickListener(v -> {
            if (!activeArtistName.isEmpty()) openArtistPage(activeArtistName, activeArtistBrowseId);
        });
        albMeta.addView(albumTitleView);
        albMeta.addView(albumArtistView);
        albHero.addView(albMeta, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        albumHeaderWrap.addView(albHero);
        mainContainer.addView(albumHeaderWrap);

        // 5. Playlist Detail Action Bar (Back + Title + Offline Mode Download + Play CTA)
        playlistDetailBar = new LinearLayout(this);
        playlistDetailBar.setOrientation(LinearLayout.HORIZONTAL);
        playlistDetailBar.setGravity(Gravity.CENTER_VERTICAL);
        playlistDetailBar.setPadding(dp(sidePadDp), dp(4), dp(sidePadDp), dp(10));
        playlistDetailBar.setVisibility(View.GONE);

        LinearLayout btnBackLib = makeIconTextButton(VectorIcons.Kind.ARROW_BACK, "Pustaka", BG_SURFACE, BORDER_SUBTLE, FG_PRIMARY, 36, 8);
        btnBackLib.setOnClickListener(v -> openLibraryMode(activePlaylistOfflineOnly ? "offline" : "playlists"));

        playlistDetailTitle = new TextView(this);
        playlistDetailTitle.setTextColor(FG_PRIMARY);
        playlistDetailTitle.setTextSize(15);
        playlistDetailTitle.setTypeface(Typeface.DEFAULT_BOLD);
        playlistDetailTitle.setSingleLine(true);
        playlistDetailTitle.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams pdtLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pdtLp.leftMargin = dp(10);
        pdtLp.rightMargin = dp(8);
        playlistDetailTitle.setLayoutParams(pdtLp);

        btnPlaylistOffline = new LinearLayout(this);
        btnPlaylistOffline.setOrientation(LinearLayout.HORIZONTAL);
        btnPlaylistOffline.setGravity(Gravity.CENTER_VERTICAL);
        btnPlaylistOffline.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        btnPlaylistOffline.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams pofLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        pofLp.rightMargin = dp(8);
        btnPlaylistOffline.setLayoutParams(pofLp);
        btnPlaylistOffline.setContentDescription("Mode Offline Playlist");
        playlistOfflineIcon = new ImageView(this);
        playlistOfflineIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.DOWNLOAD, FG_PRIMARY, dp(15)));
        playlistOfflineTxt = new TextView(this);
        playlistOfflineTxt.setText("Offline");
        playlistOfflineTxt.setTextColor(FG_PRIMARY);
        playlistOfflineTxt.setTextSize(12);
        playlistOfflineTxt.setTypeface(Typeface.DEFAULT_BOLD);
        playlistOfflineTxt.setPadding(dp(6), 0, 0, 0);
        btnPlaylistOffline.addView(playlistOfflineIcon);
        btnPlaylistOffline.addView(playlistOfflineTxt);
        btnPlaylistOffline.setOnClickListener(v -> handleOfflineToggle(activePlaylistId, activePlaylistName, activePlaylistCover, activePlaylistRawTracksJson, false));

        // Primary playback CTA uses full pill radius intentionally (R-11 hierarchy)
        LinearLayout btnPlayAllPlaylist = makeIconTextButton(VectorIcons.Kind.PLAY, "Putar", ACCENT, 0, Color.BLACK, 36, 18);
        btnPlayAllPlaylist.setOnClickListener(v -> {
            if (!visibleTracks.isEmpty()) sendServiceAction(MusicPlaybackService.ACTION_PLAY_INDEX, "index", 0, true);
        });

        btnPlaylistMore = new FrameLayout(this);
        btnPlaylistMore.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        LinearLayout.LayoutParams pmLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        pmLp.leftMargin = dp(8);
        btnPlaylistMore.setLayoutParams(pmLp);
        btnPlaylistMore.setContentDescription("Opsi Playlist");
        ImageView pmIc = new ImageView(this);
        pmIc.setImageDrawable(VectorIcons.make(VectorIcons.Kind.MORE_VERT, FG_PRIMARY, dp(18)));
        pmIc.setLayoutParams(new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        btnPlaylistMore.addView(pmIc);
        btnPlaylistMore.setOnClickListener(v -> {
            PlaylistRow cur = new PlaylistRow(
                activePlaylistId, activePlaylistName, "", activePlaylistCover,
                visibleTracks.size(), false, activePlaylistIsSystem
            );
            showPlaylistOptionsSheet(cur);
        });

        playlistDetailBar.addView(btnBackLib);
        playlistDetailBar.addView(playlistDetailTitle);
        playlistDetailBar.addView(btnPlaylistOffline);
        playlistDetailBar.addView(btnPlayAllPlaylist);
        playlistDetailBar.addView(btnPlaylistMore);
        mainContainer.addView(playlistDetailBar);

        // 6. Queue Header Bar (Smart Shuffle AI 10-track batch control + Save + Clear)
        queueHeaderWrap = new LinearLayout(this);
        queueHeaderWrap.setOrientation(LinearLayout.VERTICAL);
        queueHeaderWrap.setPadding(dp(sidePadDp), dp(2), dp(sidePadDp), dp(8));
        queueHeaderWrap.setVisibility(View.GONE);

        queueStatusHint = new TextView(this);
        queueStatusHint.setText("Geser kiri hapus · Geser kanan Play Next · Seret grip urutkan");
        queueStatusHint.setTextColor(FG_SECONDARY);
        queueStatusHint.setTextSize(11);
        LinearLayout.LayoutParams qhLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qhLp.bottomMargin = dp(6);
        queueStatusHint.setLayoutParams(qhLp);

        LinearLayout qBtnRow = new LinearLayout(this);
        qBtnRow.setOrientation(LinearLayout.HORIZONTAL);
        qBtnRow.setGravity(Gravity.CENTER_VERTICAL);

        btnQueueSmartAi = new LinearLayout(this);
        btnQueueSmartAi.setOrientation(LinearLayout.HORIZONTAL);
        btnQueueSmartAi.setGravity(Gravity.CENTER_VERTICAL);
        btnQueueSmartAi.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        btnQueueSmartAi.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams qsLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32));
        qsLp.rightMargin = dp(8);
        btnQueueSmartAi.setLayoutParams(qsLp);
        btnQueueSmartAi.setContentDescription("Toggle Smart Shuffle AI");
        queueSmartAiIcon = new ImageView(this);
        queueSmartAiIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.SPARKLE, FG_SECONDARY, dp(14)));
        queueSmartAiTxt = new TextView(this);
        queueSmartAiTxt.setText("Smart AI");
        queueSmartAiTxt.setTextColor(FG_PRIMARY);
        queueSmartAiTxt.setTextSize(11);
        queueSmartAiTxt.setTypeface(Typeface.DEFAULT_BOLD);
        queueSmartAiTxt.setPadding(dp(5), 0, 0, 0);
        btnQueueSmartAi.addView(queueSmartAiIcon);
        btnQueueSmartAi.addView(queueSmartAiTxt);
        btnQueueSmartAi.setOnClickListener(v -> {
            animateChipTap(btnQueueSmartAi);
            if ("smart_ai".equals(shuffleMode)) {
                shuffleMode = RustBridge.setShuffleMode("off");
                updateShuffleButtonUi();
                notifyQueueChanged();
                refreshQueueAsync();
                Toast.makeText(this, "Smart Shuffle AI dimatikan", Toast.LENGTH_SHORT).show();
            } else {
                activateSmartShuffleAiReshuffle();
            }
        });

        Button btnSaveQueue = makeChip("Simpan Playlist", BG_SURFACE, BORDER_SUBTLE, ACCENT, 32);
        btnSaveQueue.setTextSize(11);
        LinearLayout.LayoutParams sqLp = (LinearLayout.LayoutParams) btnSaveQueue.getLayoutParams();
        sqLp.rightMargin = dp(8);
        btnSaveQueue.setLayoutParams(sqLp);
        btnSaveQueue.setOnClickListener(v -> promptSaveQueueAsPlaylist());

        Button btnClearQueue = makeChip("Bersihkan", BG_SURFACE, BORDER_SUBTLE, FG_SECONDARY, 32);
        btnClearQueue.setTextSize(11);
        btnClearQueue.setOnClickListener(v -> {
            io.execute(() -> {
                int n = RustBridge.clearUpcomingQueue();
                notifyQueueChanged();
                uiSafe(() -> Toast.makeText(this, n + " lagu antrean dibersihkan", Toast.LENGTH_SHORT).show());
                refreshQueueAsync();
            });
        });

        qBtnRow.addView(btnQueueSmartAi);
        qBtnRow.addView(btnSaveQueue);
        qBtnRow.addView(btnClearQueue);

        queueHeaderWrap.addView(queueStatusHint);
        queueHeaderWrap.addView(qBtnRow);
        mainContainer.addView(queueHeaderWrap);

        // 7. Dynamic Filter Trigger Row (vector Sliders icon + Chevron, ZERO lightning emoji!)
        filterRowWrap = new LinearLayout(this);
        filterRowWrap.setOrientation(LinearLayout.HORIZONTAL);
        filterRowWrap.setGravity(Gravity.CENTER_VERTICAL);
        filterRowWrap.setPadding(dp(sidePadDp), dp(2), dp(sidePadDp), dp(6));

        subtitleStatus = new TextView(this);
        subtitleStatus.setText("Memuat katalog musik...");
        subtitleStatus.setTextColor(FG_SECONDARY);
        subtitleStatus.setTextSize(12);
        subtitleStatus.setSingleLine(true);
        subtitleStatus.setEllipsize(TextUtils.TruncateAt.END);
        subtitleStatus.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnFilterToggle = new LinearLayout(this);
        btnFilterToggle.setOrientation(LinearLayout.HORIZONTAL);
        btnFilterToggle.setGravity(Gravity.CENTER_VERTICAL);
        btnFilterToggle.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        btnFilterToggle.setPadding(dp(10), 0, dp(10), 0);
        btnFilterToggle.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)));
        btnFilterToggle.setOnClickListener(v -> toggleDynamicFilterPanel(!filterExpanded));

        filterToggleIcon = new ImageView(this);
        filterToggleIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.FILTER, FG_PRIMARY, dp(15)));

        filterToggleLabel = new TextView(this);
        filterToggleLabel.setText("Filter");
        filterToggleLabel.setTextColor(FG_PRIMARY);
        filterToggleLabel.setTextSize(12);
        filterToggleLabel.setPadding(dp(6), 0, dp(4), 0);

        filterChevronIcon = new ImageView(this);
        filterChevronIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.CHEVRON_DOWN, FG_SECONDARY, dp(14)));

        btnFilterToggle.addView(filterToggleIcon);
        btnFilterToggle.addView(filterToggleLabel);
        btnFilterToggle.addView(filterChevronIcon);

        filterRowWrap.addView(subtitleStatus);
        filterRowWrap.addView(btnFilterToggle);
        mainContainer.addView(filterRowWrap);

        buildDynamicFilterCard(sidePadDp);
        mainContainer.addView(filterPanelCard);

        // 8. Main Content Area (ListView + Dedicated Empty/Loading/Error State Overlay)
        FrameLayout contentArea = new FrameLayout(this);
        contentArea.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        mainList = new ListView(this);
        mainList.setBackgroundColor(BG_CANVAS);
        mainList.setDivider(null);
        mainList.setDividerHeight(0);
        mainList.setPadding(0, dp(2), 0, dp(10));
        mainList.setClipToPadding(false);
        mainList.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        trackAdapter = new TrackListAdapter(sidePadDp);
        playlistAdapter = new PlaylistListAdapter(sidePadDp);
        queueAdapter = new QueueListAdapter(sidePadDp);
        lyricAdapter = new LyricListAdapter();
        mainList.setAdapter(trackAdapter);

        mainList.setOnItemClickListener((parent, view, position, id) -> {
            if ("library".equals(currentTab) && ("playlists".equals(currentLibMode) || "offline".equals(currentLibMode))) {
                if (position < libraryPlaylists.size()) {
                    PlaylistRow pr = libraryPlaylists.get(position);
                    if (pr.isLikedShortcut) openLibraryMode("liked");
                    else {
                        activePlaylistId = pr.id;
                        activePlaylistName = pr.name;
                        activePlaylistCover = pr.coverUrl;
                        activePlaylistIsSystem = pr.isSystem;
                        activePlaylistOfflineOnly = "offline".equals(currentLibMode);
                        openLibraryMode("playlist_detail");
                    }
                }
            }
        });

        stateBox = new LinearLayout(this);
        stateBox.setOrientation(LinearLayout.VERTICAL);
        stateBox.setGravity(Gravity.CENTER);
        stateBox.setPadding(dp(32), dp(32), dp(32), dp(32));
        stateBox.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        stateBox.setVisibility(View.GONE);

        stateIcon = new ImageView(this);
        LinearLayout.LayoutParams siLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        siLp.bottomMargin = dp(12);
        stateIcon.setLayoutParams(siLp);

        stateTitle = new TextView(this);
        stateTitle.setTextColor(FG_PRIMARY);
        stateTitle.setTextSize(16);
        stateTitle.setTypeface(Typeface.DEFAULT_BOLD);
        stateTitle.setGravity(Gravity.CENTER);

        stateDesc = new TextView(this);
        stateDesc.setTextColor(FG_SECONDARY);
        stateDesc.setTextSize(13);
        stateDesc.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams sdLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sdLp.topMargin = dp(6);
        sdLp.bottomMargin = dp(16);
        stateDesc.setLayoutParams(sdLp);

        stateActionBtn = makeChip("Coba Lagi", BG_SURFACE, BORDER_SUBTLE, FG_PRIMARY, 38);
        stateActionBtn.setVisibility(View.GONE);

        stateBox.addView(stateIcon);
        stateBox.addView(stateTitle);
        stateBox.addView(stateDesc);
        stateBox.addView(stateActionBtn);

        contentArea.addView(mainList);
        contentArea.addView(stateBox);
        mainContainer.addView(contentArea);

        // 9. Floating Mini Player Card (10dp structural radius, vector Play/Next, live EqualizerView)
        miniPlayerCard = new LinearLayout(this);
        miniPlayerCard.setOrientation(LinearLayout.VERTICAL);
        miniPlayerCard.setBackground(box(BG_MINI, BORDER_SUBTLE, 10));
        LinearLayout.LayoutParams mpLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mpLp.setMargins(dp(10), dp(4), dp(10), dp(6));
        miniPlayerCard.setLayoutParams(mpLp);
        miniPlayerCard.setVisibility(View.GONE);

        LinearLayout miniRow = new LinearLayout(this);
        miniRow.setOrientation(LinearLayout.HORIZONTAL);
        miniRow.setGravity(Gravity.CENTER_VERTICAL);
        miniRow.setPadding(dp(10), dp(8), dp(10), dp(8));

        // Spotify-style finger gestures on Mini Player:
        // Swipe left = Next track, Swipe right = Prev track, Swipe up or Tap = Open Now Playing
        miniPlayerCard.setOnTouchListener(new View.OnTouchListener() {
            float downX = 0f, downY = 0f;
            int mode = 0; // 0 = tap, 1 = horizontal skip, 2 = vertical expand

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = ev.getRawX();
                        downY = ev.getRawY();
                        mode = 0;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = ev.getRawX() - downX;
                        float dy = ev.getRawY() - downY;
                        if (mode == 0) {
                            if (Math.abs(dx) > touchSlopPx && Math.abs(dx) > Math.abs(dy) * 1.2f) {
                                mode = 1;
                            } else if (dy < -touchSlopPx && Math.abs(dy) > Math.abs(dx) * 1.2f) {
                                mode = 2;
                            }
                        }
                        if (mode == 1) {
                            float clamped = Math.max(-dp(76), Math.min(dp(76), dx * 0.55f));
                            miniRow.setTranslationX(clamped);
                            return true;
                        } else if (mode == 2) {
                            float clampedY = Math.max(-dp(40), Math.min(0f, dy * 0.35f));
                            miniPlayerCard.setTranslationY(clampedY);
                            return true;
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        float fdx = ev.getRawX() - downX;
                        float fdy = ev.getRawY() - downY;
                        boolean isUp = (ev.getActionMasked() == MotionEvent.ACTION_UP);
                        miniRow.animate().translationX(0f).setDuration(170).start();
                        miniPlayerCard.animate().translationY(0f).setDuration(170).start();
                        if (isUp) {
                            if (mode == 1) {
                                if (fdx < -dp(54)) {
                                    sendServiceAction(MusicPlaybackService.ACTION_NEXT, null, 0, false);
                                } else if (fdx > dp(54)) {
                                    sendServiceAction(MusicPlaybackService.ACTION_PREV, null, 0, false);
                                }
                            } else if (mode == 2) {
                                if (fdy < -dp(36)) toggleNowPlayingSheet(true);
                            } else {
                                toggleNowPlayingSheet(true);
                            }
                        }
                        mode = 0;
                        return true;
                }
                return false;
            }
        });

        miniArt = new ImageView(this);
        miniArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
        LinearLayout.LayoutParams maLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        maLp.rightMargin = dp(12);
        miniArt.setLayoutParams(maLp);
        ArtworkLoader.applyRoundedOutline(miniArt, dp(6));
        miniArt.setBackgroundColor(BG_CARD);

        LinearLayout miniMeta = new LinearLayout(this);
        miniMeta.setOrientation(LinearLayout.VERTICAL);
        miniMeta.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout miniTitleRow = new LinearLayout(this);
        miniTitleRow.setOrientation(LinearLayout.HORIZONTAL);
        miniTitleRow.setGravity(Gravity.CENTER_VERTICAL);

        miniEq = new EqualizerView(this);
        LinearLayout.LayoutParams eqLp = new LinearLayout.LayoutParams(dp(14), dp(14));
        eqLp.rightMargin = dp(6);
        miniEq.setLayoutParams(eqLp);
        miniEq.setVisibility(View.GONE);

        miniTitle = new TextView(this);
        miniTitle.setText(activeTrackTitle);
        miniTitle.setTextColor(FG_PRIMARY);
        miniTitle.setTypeface(Typeface.DEFAULT_BOLD);
        miniTitle.setTextSize(14);
        miniTitle.setSingleLine(true);
        miniTitle.setEllipsize(TextUtils.TruncateAt.END);

        miniTitleRow.addView(miniEq);
        miniTitleRow.addView(miniTitle);

        miniArtist = new TextView(this);
        miniArtist.setText(activeTrackArtist);
        miniArtist.setTextColor(FG_SECONDARY);
        miniArtist.setTextSize(12);
        miniArtist.setSingleLine(true);
        miniArtist.setEllipsize(TextUtils.TruncateAt.END);

        miniMeta.addView(miniTitleRow);
        miniMeta.addView(miniArtist);

        FrameLayout miniPlayWrap = new FrameLayout(this);
        miniPlayWrap.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        miniPlayWrap.setContentDescription("Play atau Pause");
        miniPlayWrap.setOnClickListener(v -> sendServiceAction(MusicPlaybackService.ACTION_TOGGLE, null, 0, false));
        miniPlayIcon = new ImageView(this);
        miniPlayIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.PLAY, FG_PRIMARY, dp(20)));
        miniPlayIcon.setLayoutParams(new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        miniPlayWrap.addView(miniPlayIcon);

        FrameLayout miniNextWrap = new FrameLayout(this);
        miniNextWrap.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(44)));
        miniNextWrap.setContentDescription("Lagu Berikutnya");
        miniNextWrap.setOnClickListener(v -> sendServiceAction(MusicPlaybackService.ACTION_NEXT, null, 0, false));
        ImageView miniNextIcon = new ImageView(this);
        miniNextIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.NEXT, FG_SECONDARY, dp(18)));
        miniNextIcon.setLayoutParams(new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        miniNextWrap.addView(miniNextIcon);

        miniRow.addView(miniArt);
        miniRow.addView(miniMeta);
        miniRow.addView(miniPlayWrap);
        miniRow.addView(miniNextWrap);
        miniPlayerCard.addView(miniRow);

        miniProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        miniProgress.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)));
        miniProgress.setProgressDrawable(box(ACCENT, 0, 2));
        miniProgress.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        miniProgress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.parseColor("#3D3D3D")));
        miniPlayerCard.addView(miniProgress);

        mainContainer.addView(miniPlayerCard);

        // 10. Clean Vector Bottom Navigation Bar
        View hairline = new View(this);
        hairline.setBackgroundColor(BORDER_SUBTLE);
        hairline.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        mainContainer.addView(hairline);

        LinearLayout navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.HORIZONTAL);
        navBar.setBackgroundColor(BG_CANVAS);
        navBar.setPadding(dp(4), dp(6), dp(4), dp(8));

        ImageView[] hIc = new ImageView[1]; TextView[] hTx = new TextView[1];
        LinearLayout navHome = makeNavItem(VectorIcons.Kind.HOME, "Home", hIc, hTx);
        navHomeIcon = hIc[0]; navHomeTxt = hTx[0];
        navHome.setOnClickListener(v -> switchTab("home"));

        ImageView[] sIc = new ImageView[1]; TextView[] sTx = new TextView[1];
        LinearLayout navSearch = makeNavItem(VectorIcons.Kind.SEARCH, "Cari", sIc, sTx);
        navSearchIcon = sIc[0]; navSearchTxt = sTx[0];
        navSearch.setOnClickListener(v -> switchTab("search"));

        ImageView[] lIc = new ImageView[1]; TextView[] lTx = new TextView[1];
        LinearLayout navLibrary = makeNavItem(VectorIcons.Kind.LIBRARY, "Pustaka", lIc, lTx);
        navLibraryIcon = lIc[0]; navLibraryTxt = lTx[0];
        navLibrary.setOnClickListener(v -> switchTab("library"));

        ImageView[] qIc = new ImageView[1]; TextView[] qTx = new TextView[1];
        LinearLayout navQueue = makeNavItem(VectorIcons.Kind.QUEUE, "Antrean", qIc, qTx);
        navQueueIcon = qIc[0]; navQueueTxt = qTx[0];
        navQueue.setOnClickListener(v -> switchTab("queue"));

        navBar.addView(navHome);
        navBar.addView(navSearch);
        navBar.addView(navLibrary);
        navBar.addView(navQueue);
        mainContainer.addView(navBar);

        rootFrame.addView(mainContainer);

        // 11. Fullscreen Now Playing Sheet
        buildNowPlayingSheet(dm);
        rootFrame.addView(nowPlayingSheet);

        setContentView(rootFrame);
        updateNavStyles();
        updateDynamicFilterUi();
    }

    private void showState(VectorIcons.Kind kind, String title, String desc, String actionText, Runnable onAction) {
        stateIcon.setImageDrawable(VectorIcons.make(kind, FG_MUTED, dp(36)));
        stateTitle.setText(title);
        stateDesc.setText(desc);
        if (actionText != null && onAction != null) {
            stateActionBtn.setText(actionText);
            stateActionBtn.setVisibility(View.VISIBLE);
            stateActionBtn.setOnClickListener(v -> onAction.run());
        } else {
            stateActionBtn.setVisibility(View.GONE);
        }
        stateBox.setVisibility(View.VISIBLE);
        mainList.setVisibility(View.GONE);
    }

    private void hideState() {
        stateBox.setVisibility(View.GONE);
        mainList.setVisibility(View.VISIBLE);
    }

    private void buildDynamicFilterCard(int sidePadDp) {
        filterPanelCard = new LinearLayout(this);
        filterPanelCard.setOrientation(LinearLayout.VERTICAL);
        filterPanelCard.setBackground(box(BG_PANEL, BORDER_SUBTLE, 10));
        filterPanelCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fLp.setMargins(dp(sidePadDp), dp(2), dp(sidePadDp), dp(10));
        filterPanelCard.setLayoutParams(fLp);
        filterPanelCard.setVisibility(View.GONE);

        TextView lblSort = new TextView(this);
        lblSort.setText("Urutkan berdasarkan");
        lblSort.setTextColor(FG_SECONDARY);
        lblSort.setTextSize(12);
        lblSort.setTypeface(Typeface.DEFAULT_BOLD);
        lblSort.setPadding(dp(2), 0, 0, dp(6));
        filterPanelCard.addView(lblSort);

        HorizontalScrollView sortScroll = new HorizontalScrollView(this);
        sortScroll.setHorizontalScrollBarEnabled(false);
        sortChipsStrip = new LinearLayout(this);
        sortChipsStrip.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < SORT_LABELS.length; i++) {
            final String val = SORT_VALUES[i];
            Button b = makeChip(SORT_LABELS[i], BG_SURFACE, BORDER_SUBTLE, FG_PRIMARY, 32);
            b.setTextSize(12);
            b.setTag(val);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) b.getLayoutParams();
            lp.leftMargin = (i == 0) ? 0 : dp(7);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                currentSort = val;
                animateChipTap(b);
                updateDynamicFilterUi();
                reloadCurrentTab();
            });
            sortChipsStrip.addView(b);
        }
        sortScroll.addView(sortChipsStrip);
        filterPanelCard.addView(sortScroll);

        TextView lblYear = new TextView(this);
        lblYear.setText("Tahun atau era rilis");
        lblYear.setTextColor(FG_SECONDARY);
        lblYear.setTextSize(12);
        lblYear.setTypeface(Typeface.DEFAULT_BOLD);
        lblYear.setPadding(dp(2), dp(10), 0, dp(6));
        filterPanelCard.addView(lblYear);

        HorizontalScrollView yearScroll = new HorizontalScrollView(this);
        yearScroll.setHorizontalScrollBarEnabled(false);
        yearChipsStrip = new LinearLayout(this);
        yearChipsStrip.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < YEAR_LABELS.length; i++) {
            final String val = YEAR_VALUES[i];
            Button b = makeChip(YEAR_LABELS[i], BG_SURFACE, BORDER_SUBTLE, FG_PRIMARY, 32);
            b.setTextSize(12);
            b.setTag(val);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) b.getLayoutParams();
            lp.leftMargin = (i == 0) ? 0 : dp(7);
            b.setLayoutParams(lp);
            b.setOnClickListener(v -> {
                currentYear = val;
                animateChipTap(b);
                updateDynamicFilterUi();
                reloadCurrentTab();
            });
            yearChipsStrip.addView(b);
        }
        yearScroll.addView(yearChipsStrip);
        filterPanelCard.addView(yearScroll);

        LinearLayout foot = new LinearLayout(this);
        foot.setOrientation(LinearLayout.HORIZONTAL);
        foot.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams ftLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ftLp.topMargin = dp(10);
        foot.setLayoutParams(ftLp);

        filterSummaryText = new TextView(this);
        filterSummaryText.setTextColor(FG_SECONDARY);
        filterSummaryText.setTextSize(11);
        filterSummaryText.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        btnResetFilter = makeChip("Reset", BG_SURFACE, BORDER_SUBTLE, FG_PRIMARY, 28);
        btnResetFilter.setTextSize(11);
        btnResetFilter.setOnClickListener(v -> {
            currentSort = "trend";
            currentYear = "all";
            animateChipTap(btnResetFilter);
            updateDynamicFilterUi();
            reloadCurrentTab();
        });

        foot.addView(filterSummaryText);
        foot.addView(btnResetFilter);
        filterPanelCard.addView(foot);
    }

    private void toggleDynamicFilterPanel(boolean open) {
        filterExpanded = open;
        updateDynamicFilterUi();
        if (open) {
            filterPanelCard.setVisibility(View.VISIBLE);
            filterPanelCard.setAlpha(0f);
            filterPanelCard.setTranslationY(-dp(8));
            filterPanelCard.animate().alpha(1f).translationY(0f).setDuration(180).start();
        } else {
            filterPanelCard.animate().alpha(0f).translationY(-dp(6)).setDuration(140)
                .withEndAction(() -> { if (!filterExpanded) filterPanelCard.setVisibility(View.GONE); })
                .start();
        }
    }

    private void updateDynamicFilterUi() {
        int activeCount = 0;
        if (!"trend".equals(currentSort)) activeCount++;
        if (!"all".equals(currentYear)) activeCount++;

        VectorIcons.Kind chevKind = filterExpanded ? VectorIcons.Kind.CHEVRON_UP : VectorIcons.Kind.CHEVRON_DOWN;
        if (activeCount > 0) {
            btnFilterToggle.setBackground(box(ACCENT, 0, 8));
            filterToggleIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.FILTER, Color.BLACK, dp(15)));
            filterToggleLabel.setText("Filter (" + activeCount + ")");
            filterToggleLabel.setTextColor(Color.BLACK);
            filterToggleLabel.setTypeface(Typeface.DEFAULT_BOLD);
            filterChevronIcon.setImageDrawable(VectorIcons.make(chevKind, Color.BLACK, dp(14)));
        } else {
            btnFilterToggle.setBackground(box(BG_SURFACE, filterExpanded ? ACCENT : BORDER_SUBTLE, 8));
            int tint = filterExpanded ? ACCENT : FG_PRIMARY;
            filterToggleIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.FILTER, tint, dp(15)));
            filterToggleLabel.setText("Filter");
            filterToggleLabel.setTextColor(tint);
            filterToggleLabel.setTypeface(Typeface.DEFAULT);
            filterChevronIcon.setImageDrawable(VectorIcons.make(chevKind, tint, dp(14)));
        }

        String sortLbl = "Selera + Trend";
        for (int i = 0; i < sortChipsStrip.getChildCount(); i++) {
            Button b = (Button) sortChipsStrip.getChildAt(i);
            boolean sel = currentSort.equals(b.getTag());
            if (sel) sortLbl = b.getText().toString();
            b.setBackground(box(sel ? ACCENT : BG_SURFACE, sel ? 0 : BORDER_SUBTLE, 8));
            b.setTextColor(sel ? Color.BLACK : FG_PRIMARY);
            b.setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
        String yearLbl = "Semua";
        for (int i = 0; i < yearChipsStrip.getChildCount(); i++) {
            Button b = (Button) yearChipsStrip.getChildAt(i);
            boolean sel = currentYear.equals(b.getTag());
            if (sel) yearLbl = b.getText().toString();
            b.setBackground(box(sel ? ACCENT : BG_SURFACE, sel ? 0 : BORDER_SUBTLE, 8));
            b.setTextColor(sel ? Color.BLACK : FG_PRIMARY);
            b.setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
        filterSummaryText.setText("Aktif: " + sortLbl + " · Era " + yearLbl);
        btnResetFilter.setVisibility(activeCount > 0 ? View.VISIBLE : View.GONE);
    }

    private void animateChipTap(View v) {
        v.setScaleX(0.95f);
        v.setScaleY(0.95f);
        v.animate().scaleX(1f).scaleY(1f).setDuration(130).start();
    }

    private void buildNowPlayingSheet(DisplayMetrics dm) {
        nowPlayingSheet = new LinearLayout(this);
        nowPlayingSheet.setOrientation(LinearLayout.VERTICAL);
        nowPlayingSheet.setBackgroundColor(BG_CANVAS);
        nowPlayingSheet.setPadding(dp(22), dp(14), dp(22), dp(18));
        nowPlayingSheet.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        nowPlayingSheet.setVisibility(View.GONE);
        nowPlayingSheet.setClickable(true);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        FrameLayout btnClose = new FrameLayout(this);
        btnClose.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        btnClose.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(38)));
        btnClose.setContentDescription("Tutup Now Playing");
        btnClose.setOnClickListener(v -> toggleNowPlayingSheet(false));
        ImageView closeIc = new ImageView(this);
        closeIc.setImageDrawable(VectorIcons.make(VectorIcons.Kind.CHEVRON_DOWN, FG_PRIMARY, dp(20)));
        closeIc.setLayoutParams(new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        btnClose.addView(closeIc);

        TextView lbl = new TextView(this);
        lbl.setText("Sedang Diputar");
        lbl.setTextColor(FG_SECONDARY);
        lbl.setTextSize(13);
        lbl.setTypeface(Typeface.DEFAULT_BOLD);
        lbl.setGravity(Gravity.CENTER);
        lbl.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        npSleepBtn = new LinearLayout(this);
        npSleepBtn.setOrientation(LinearLayout.HORIZONTAL);
        npSleepBtn.setGravity(Gravity.CENTER_VERTICAL);
        npSleepBtn.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        npSleepBtn.setPadding(dp(10), 0, dp(10), 0);
        npSleepBtn.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)));
        npSleepBtn.setOnClickListener(v -> showSleepDialog());

        npSleepIcon = new ImageView(this);
        npSleepIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.MOON, FG_SECONDARY, dp(16)));
        npSleepTxt = new TextView(this);
        npSleepTxt.setText("Sleep");
        npSleepTxt.setTextColor(FG_SECONDARY);
        npSleepTxt.setTextSize(12);
        npSleepTxt.setPadding(dp(6), 0, 0, 0);
        npSleepBtn.addView(npSleepIcon);
        npSleepBtn.addView(npSleepTxt);

        top.addView(btnClose);
        top.addView(lbl);
        top.addView(npSleepBtn);
        // Drag down on top bar to dismiss Now Playing sheet
        top.setOnTouchListener(new View.OnTouchListener() {
            float downY = 0f;
            float dy = 0f;

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY = ev.getRawY();
                        dy = 0f;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        dy = Math.max(0f, ev.getRawY() - downY);
                        nowPlayingSheet.setTranslationY(dy);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (dy > dp(100)) {
                            toggleNowPlayingSheet(false);
                        } else {
                            nowPlayingSheet.animate().translationY(0f).setDuration(180).start();
                        }
                        return true;
                }
                return false;
            }
        });
        nowPlayingSheet.addView(top);

        FrameLayout centerFrame = new FrameLayout(this);
        LinearLayout.LayoutParams cfLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        cfLp.topMargin = dp(16);
        cfLp.bottomMargin = dp(16);
        centerFrame.setLayoutParams(cfLp);

        int artSizePx = Math.min(dp(280), Math.min(dm.widthPixels - dp(64), dm.heightPixels / 3));
        npArtContainer = new LinearLayout(this);
        npArtContainer.setGravity(Gravity.CENTER);
        npArtContainer.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        npArt = new ImageView(this);
        npArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
        npArt.setLayoutParams(new LinearLayout.LayoutParams(artSizePx, artSizePx));
        ArtworkLoader.applyRoundedOutline(npArt, dp(10));
        npArt.setBackgroundColor(BG_CARD);
        npArtContainer.addView(npArt);

        // Spotify gestures on Now Playing artwork:
        // Swipe left/right = Next/Prev track, Drag down = Dismiss sheet smoothly
        npArtContainer.setOnTouchListener(new View.OnTouchListener() {
            float downX = 0f, downY = 0f;
            int axis = 0; // 1 = horizontal track skip, 2 = vertical dismiss

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = ev.getRawX();
                        downY = ev.getRawY();
                        axis = 0;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = ev.getRawX() - downX;
                        float dy = ev.getRawY() - downY;
                        if (axis == 0) {
                            if (Math.abs(dx) > touchSlopPx && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                                axis = 1;
                            } else if (dy > touchSlopPx && dy > Math.abs(dx) * 1.15f) {
                                axis = 2;
                            }
                        }
                        if (axis == 1) {
                            float clamped = Math.max(-dp(110), Math.min(dp(110), dx * 0.6f));
                            npArt.setTranslationX(clamped);
                            return true;
                        } else if (axis == 2) {
                            nowPlayingSheet.setTranslationY(Math.max(0f, dy));
                            return true;
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        float fdx = ev.getRawX() - downX;
                        float fdy = ev.getRawY() - downY;
                        boolean isUp = (ev.getActionMasked() == MotionEvent.ACTION_UP);
                        if (axis == 1) {
                            npArt.animate().translationX(0f).setDuration(180).start();
                            if (isUp) {
                                if (fdx < -dp(64)) {
                                    sendServiceAction(MusicPlaybackService.ACTION_NEXT, null, 0, false);
                                } else if (fdx > dp(64)) {
                                    sendServiceAction(MusicPlaybackService.ACTION_PREV, null, 0, false);
                                }
                            }
                        } else if (axis == 2) {
                            if (isUp && fdy > dp(110)) {
                                toggleNowPlayingSheet(false);
                            } else {
                                nowPlayingSheet.animate().translationY(0f).setDuration(180).start();
                            }
                        }
                        axis = 0;
                        return true;
                }
                return false;
            }
        });

        LinearLayout lyricsWrap = new LinearLayout(this);
        lyricsWrap.setOrientation(LinearLayout.VERTICAL);
        lyricsWrap.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 10));
        lyricsWrap.setPadding(dp(12), dp(10), dp(12), dp(10));
        lyricsWrap.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        lyricsWrap.setVisibility(View.GONE);

        npLyricsToggleHint = new TextView(this);
        npLyricsToggleHint.setText("Ketuk baris lirik untuk melompat ke detik tersebut");
        npLyricsToggleHint.setTextColor(FG_MUTED);
        npLyricsToggleHint.setTextSize(11);
        npLyricsToggleHint.setPadding(dp(6), 0, dp(6), dp(6));

        npLyricsList = new ListView(this);
        npLyricsList.setDivider(null);
        npLyricsList.setAdapter(lyricAdapter);
        npLyricsList.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        npLyricsList.setOnItemClickListener((p, v, pos, id) -> {
            if (pos < lyricTimesMs.size()) {
                sendServiceAction(MusicPlaybackService.ACTION_SEEK, "positionMs", lyricTimesMs.get(pos).intValue(), false);
            }
        });

        lyricsWrap.addView(npLyricsToggleHint);
        lyricsWrap.addView(npLyricsList);

        centerFrame.addView(npArtContainer);
        centerFrame.addView(lyricsWrap);
        nowPlayingSheet.addView(centerFrame);

        npTitle = new TextView(this);
        npTitle.setText(activeTrackTitle);
        npTitle.setTextColor(FG_PRIMARY);
        npTitle.setTextSize(20);
        npTitle.setTypeface(Typeface.DEFAULT_BOLD);
        npTitle.setSingleLine(true);
        npTitle.setEllipsize(TextUtils.TruncateAt.END);

        LinearLayout npArtistRow = new LinearLayout(this);
        npArtistRow.setOrientation(LinearLayout.HORIZONTAL);
        npArtistRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams artTxtLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        artTxtLp.topMargin = dp(4);
        artTxtLp.bottomMargin = dp(12);
        npArtistRow.setLayoutParams(artTxtLp);
        npArtistRow.setContentDescription("Buka Halaman Artis");
        npArtistRow.setOnClickListener(v -> {
            if (!activeTrackArtist.isEmpty() && !"Pilih lagu untuk mulai".equals(activeTrackArtist)) {
                toggleNowPlayingSheet(false);
                openArtistPage(activeTrackArtist, "");
            }
        });

        npArtist = new TextView(this);
        npArtist.setText(activeTrackArtist);
        npArtist.setTextColor(FG_SECONDARY);
        npArtist.setTextSize(14);
        npArtist.setSingleLine(true);
        npArtist.setEllipsize(TextUtils.TruncateAt.END);
        npArtistRow.addView(npArtist);

        ImageView npArtChv = new ImageView(this);
        npArtChv.setImageDrawable(VectorIcons.make(VectorIcons.Kind.CHEVRON_RIGHT, FG_MUTED, dp(14)));
        LinearLayout.LayoutParams chvLp = new LinearLayout.LayoutParams(dp(14), dp(14));
        chvLp.leftMargin = dp(4);
        npArtistRow.addView(npArtChv, chvLp);

        nowPlayingSheet.addView(npTitle);
        nowPlayingSheet.addView(npArtistRow);

        npSeek = new SeekBar(this);
        npSeek.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));
        npSeek.setThumbTintList(android.content.res.ColorStateList.valueOf(FG_PRIMARY));
        npSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar sb) { userSeeking = true; }
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser) npElapsed.setText(fmtMs(p));
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                userSeeking = false;
                sendServiceAction(MusicPlaybackService.ACTION_SEEK, "positionMs", sb.getProgress(), false);
            }
        });
        nowPlayingSheet.addView(npSeek);

        LinearLayout timeRow = new LinearLayout(this);
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        npElapsed = new TextView(this);
        npElapsed.setText("0:00");
        npElapsed.setTextColor(FG_MUTED);
        npElapsed.setTextSize(11);
        npElapsed.setTypeface(Typeface.MONOSPACE);
        npElapsed.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        npTotal = new TextView(this);
        npTotal.setText("0:00");
        npTotal.setTextColor(FG_MUTED);
        npTotal.setTextSize(11);
        npTotal.setTypeface(Typeface.MONOSPACE);
        timeRow.addView(npElapsed);
        timeRow.addView(npTotal);
        nowPlayingSheet.addView(timeRow);

        // Transport Controls (100% Vector Icons)
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ctrlLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ctrlLp.topMargin = dp(14);
        ctrlLp.bottomMargin = dp(14);
        controls.setLayoutParams(ctrlLp);

        FrameLayout shWrap = new FrameLayout(this);
        shWrap.setLayoutParams(new LinearLayout.LayoutParams(dp(50), dp(46)));
        shWrap.setContentDescription("Shuffle dan Smart Shuffle AI");
        npShuffleIcon = new ImageView(this);
        npShuffleIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.SHUFFLE, FG_SECONDARY, dp(20)));
        npShuffleIcon.setLayoutParams(new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        npShuffleBadge = new TextView(this);
        npShuffleBadge.setText("AI");
        npShuffleBadge.setTextColor(ACCENT);
        npShuffleBadge.setTextSize(9);
        npShuffleBadge.setTypeface(Typeface.DEFAULT_BOLD);
        FrameLayout.LayoutParams sbLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        sbLp.topMargin = dp(4);
        sbLp.rightMargin = dp(4);
        npShuffleBadge.setLayoutParams(sbLp);
        npShuffleBadge.setVisibility(View.GONE);
        shWrap.addView(npShuffleIcon);
        shWrap.addView(npShuffleBadge);
        shWrap.setOnClickListener(v -> {
            String nextMode = RustBridge.cycleShuffleMode();
            if ("smart_ai".equals(nextMode)) {
                activateSmartShuffleAiReshuffle();
            } else {
                shuffleMode = nextMode;
                updateShuffleButtonUi();
                notifyQueueChanged();
                if ("queue".equals(currentTab)) refreshQueueAsync();
                if ("normal".equals(shuffleMode)) {
                    Toast.makeText(this, "Shuffle Acak aktif", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "Shuffle nonaktif", Toast.LENGTH_SHORT).show();
                }
            }
        });

        FrameLayout prevWrap = makeVectorButton(VectorIcons.Kind.PREV, FG_PRIMARY, 24, 52, null);
        prevWrap.setOnClickListener(v -> sendServiceAction(MusicPlaybackService.ACTION_PREV, null, 0, false));

        FrameLayout playCircle = new FrameLayout(this);
        playCircle.setBackground(box(FG_PRIMARY, 0, 30));
        LinearLayout.LayoutParams ppLp = new LinearLayout.LayoutParams(dp(60), dp(60));
        ppLp.leftMargin = dp(14);
        ppLp.rightMargin = dp(14);
        playCircle.setLayoutParams(ppLp);
        playCircle.setOnClickListener(v -> sendServiceAction(MusicPlaybackService.ACTION_TOGGLE, null, 0, false));
        npPlayIcon = new ImageView(this);
        npPlayIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.PLAY, Color.BLACK, dp(26)));
        npPlayIcon.setLayoutParams(new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER));
        playCircle.addView(npPlayIcon);

        FrameLayout nextWrap = makeVectorButton(VectorIcons.Kind.NEXT, FG_PRIMARY, 24, 52, null);
        nextWrap.setOnClickListener(v -> sendServiceAction(MusicPlaybackService.ACTION_NEXT, null, 0, false));

        ImageView[] rpOut = new ImageView[1];
        FrameLayout rpWrap = makeVectorButton(VectorIcons.Kind.REPEAT, FG_SECONDARY, 20, 46, rpOut);
        npRepeatIcon = rpOut[0];
        rpWrap.setOnClickListener(v -> {
            repeatMode = RustBridge.cycleRepeat();
            VectorIcons.Kind rk = "one".equals(repeatMode) ? VectorIcons.Kind.REPEAT_ONE : VectorIcons.Kind.REPEAT;
            npRepeatIcon.setImageDrawable(VectorIcons.make(rk, "off".equals(repeatMode) ? FG_SECONDARY : ACCENT, dp(20)));
            Toast.makeText(this, "Repeat: " + repeatMode.toUpperCase(), Toast.LENGTH_SHORT).show();
        });

        controls.addView(shWrap);
        controls.addView(prevWrap);
        controls.addView(playCircle);
        controls.addView(nextWrap);
        controls.addView(rpWrap);
        nowPlayingSheet.addView(controls);

        // Utility Row (Autoplay | Lirik | Antrean)
        LinearLayout utilRow = new LinearLayout(this);
        utilRow.setOrientation(LinearLayout.HORIZONTAL);
        utilRow.setGravity(Gravity.CENTER);

        npAutoplayBtn = makeChip("Autoplay ON", BG_SURFACE, BORDER_SUBTLE, ACCENT, 36);
        npAutoplayBtn.setOnClickListener(v -> {
            autoplayOn = !autoplayOn;
            if (RustBridge.isLoaded()) RustBridge.setAutoplay(autoplayOn);
            npAutoplayBtn.setText(autoplayOn ? "Autoplay ON" : "Autoplay OFF");
            npAutoplayBtn.setTextColor(autoplayOn ? ACCENT : FG_SECONDARY);
        });

        npLyricsBtn = new LinearLayout(this);
        npLyricsBtn.setOrientation(LinearLayout.HORIZONTAL);
        npLyricsBtn.setGravity(Gravity.CENTER);
        npLyricsBtn.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        npLyricsBtn.setPadding(dp(12), 0, dp(12), 0);
        LinearLayout.LayoutParams lbLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        lbLp.leftMargin = dp(8);
        npLyricsBtn.setLayoutParams(lbLp);
        npLyricsIcon = new ImageView(this);
        npLyricsIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.LYRICS, FG_PRIMARY, dp(15)));
        npLyricsTxt = new TextView(this);
        npLyricsTxt.setText("Lirik");
        npLyricsTxt.setTextColor(FG_PRIMARY);
        npLyricsTxt.setTextSize(12);
        npLyricsTxt.setPadding(dp(6), 0, 0, 0);
        npLyricsBtn.addView(npLyricsIcon);
        npLyricsBtn.addView(npLyricsTxt);
        npLyricsBtn.setOnClickListener(v -> {
            showingLyricsInSheet = !showingLyricsInSheet;
            npArtContainer.setVisibility(showingLyricsInSheet ? View.GONE : View.VISIBLE);
            lyricsWrap.setVisibility(showingLyricsInSheet ? View.VISIBLE : View.GONE);
            npLyricsBtn.setBackground(box(showingLyricsInSheet ? ACCENT : BG_SURFACE, showingLyricsInSheet ? 0 : BORDER_SUBTLE, 8));
            int c = showingLyricsInSheet ? Color.BLACK : FG_PRIMARY;
            npLyricsIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.LYRICS, c, dp(15)));
            npLyricsTxt.setTextColor(c);
            if (showingLyricsInSheet && !activeTrackId.isEmpty()) {
                loadLyricsAsync(activeTrackId, activeTrackTitle, activeTrackArtist);
            }
        });

        LinearLayout npQueueBtn = makeIconTextButton(VectorIcons.Kind.QUEUE, "Antrean", BG_SURFACE, BORDER_SUBTLE, FG_PRIMARY, 36, 8);
        LinearLayout.LayoutParams qbLp = (LinearLayout.LayoutParams) npQueueBtn.getLayoutParams();
        qbLp.leftMargin = dp(8);
        npQueueBtn.setLayoutParams(qbLp);
        npQueueBtn.setOnClickListener(v -> {
            toggleNowPlayingSheet(false);
            switchTab("queue");
        });

        utilRow.addView(npAutoplayBtn);
        utilRow.addView(npLyricsBtn);
        utilRow.addView(npQueueBtn);
        nowPlayingSheet.addView(utilRow);
    }

    private FrameLayout makeVectorButton(VectorIcons.Kind kind, int color, int iconDp, int boxDp, ImageView[] out) {
        FrameLayout wrap = new FrameLayout(this);
        wrap.setLayoutParams(new LinearLayout.LayoutParams(dp(boxDp), dp(boxDp)));
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(VectorIcons.make(kind, color, dp(iconDp)));
        iv.setLayoutParams(new FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER));
        wrap.addView(iv);
        if (out != null && out.length > 0) out[0] = iv;
        return wrap;
    }

    private LinearLayout makeIconTextButton(VectorIcons.Kind kind, String label, int bg, int stroke, int fg, int heightDp, int radiusDp) {
        LinearLayout boxView = new LinearLayout(this);
        boxView.setOrientation(LinearLayout.HORIZONTAL);
        boxView.setGravity(Gravity.CENTER);
        boxView.setBackground(box(bg, stroke, radiusDp));
        boxView.setPadding(dp(12), 0, dp(14), 0);
        boxView.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(heightDp)));

        ImageView ic = new ImageView(this);
        ic.setImageDrawable(VectorIcons.make(kind, fg, dp(15)));
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(fg);
        tv.setTextSize(12);
        tv.setTypeface(bg == ACCENT ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        tv.setPadding(dp(6), 0, 0, 0);

        boxView.addView(ic);
        boxView.addView(tv);
        return boxView;
    }

    private Button makeChip(String text, int bg, int stroke, int fg, int heightDp) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(fg);
        b.setTextSize(12);
        b.setAllCaps(false);
        b.setBackground(box(bg, stroke, 8));
        b.setPadding(dp(13), 0, dp(13), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(heightDp));
        lp.leftMargin = dp(6);
        b.setLayoutParams(lp);
        b.setMinWidth(dp(40));
        b.setMinimumWidth(dp(40));
        return b;
    }

    private LinearLayout makeNavItem(VectorIcons.Kind kind, String label, ImageView[] outIcon, TextView[] outTxt) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        col.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));

        ImageView ic = new ImageView(this);
        ic.setImageDrawable(VectorIcons.make(kind, FG_MUTED, dp(20)));
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(20), dp(20));
        icLp.bottomMargin = dp(3);
        ic.setLayoutParams(icLp);

        TextView tx = new TextView(this);
        tx.setText(label);
        tx.setTextSize(11);
        tx.setGravity(Gravity.CENTER);

        col.addView(ic);
        col.addView(tx);
        outIcon[0] = ic;
        outTxt[0] = tx;
        return col;
    }

    private void toggleNowPlayingSheet(boolean show) {
        nowPlayingVisible = show;
        float screenH = getResources().getDisplayMetrics().heightPixels;
        if (show) {
            if (!activeTrackThumb.isEmpty()) ArtworkLoader.load(npArt, activeTrackThumb, dp(260));
            nowPlayingSheet.animate().cancel();
            nowPlayingSheet.setTranslationY(screenH * 0.25f);
            nowPlayingSheet.setAlpha(0f);
            nowPlayingSheet.setVisibility(View.VISIBLE);
            nowPlayingSheet.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(200)
                .start();
        } else {
            nowPlayingSheet.animate().cancel();
            nowPlayingSheet.animate()
                .translationY(screenH * 0.3f)
                .alpha(0f)
                .setDuration(170)
                .withEndAction(() -> {
                    nowPlayingSheet.setVisibility(View.GONE);
                    nowPlayingSheet.setTranslationY(0f);
                    nowPlayingSheet.setAlpha(1f);
                })
                .start();
        }
    }

    private void updateAccountButtonUi() {
        SupabaseMusicRepo db = SupabaseMusicRepo.get(getApplicationContext());
        if (db.isLoggedIn()) {
            String uname = db.getActiveUsername();
            accountIconTop.setImageDrawable(VectorIcons.make(VectorIcons.Kind.USER, ACCENT, dp(16)));
            accountBadgeTop.setText(uname.length() > 10 ? uname.substring(0, 10) : uname);
            accountBadgeTop.setVisibility(View.VISIBLE);
            btnAccountTop.setBackground(box(BG_EMERALD_MUTED, ACCENT, 8));
        } else {
            accountIconTop.setImageDrawable(VectorIcons.make(VectorIcons.Kind.USER, FG_SECONDARY, dp(16)));
            accountBadgeTop.setVisibility(View.GONE);
            btnAccountTop.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
        }
    }

    private void notifyQueueChanged() {
        sendServiceAction(MusicPlaybackService.ACTION_QUEUE_CHANGED, null, 0, false);
    }

    private void updateMoodChips() {
        for (int i = 0; i < moodStrip.getChildCount(); i++) {
            Button b = (Button) moodStrip.getChildAt(i);
            boolean active = b.getText().toString().equals(currentMood);
            b.setBackground(box(active ? ACCENT : BG_SURFACE, active ? 0 : BORDER_SUBTLE, 8));
            b.setTextColor(active ? Color.BLACK : FG_PRIMARY);
            b.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    private void updateLibraryChips() {
        for (int i = 0; i < libChipsStrip.getChildCount(); i++) {
            View child = libChipsStrip.getChildAt(i);
            if (!(child instanceof Button)) continue;
            Button b = (Button) child;
            String tag = String.valueOf(b.getTag());
            boolean active = tag.equals(currentLibMode) || ("playlist_detail".equals(currentLibMode) && "playlists".equals(tag));
            b.setBackground(box(active ? ACCENT : BG_SURFACE, active ? 0 : BORDER_SUBTLE, 8));
            b.setTextColor(active ? Color.BLACK : FG_PRIMARY);
            b.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    private void updateNavStyles() {
        setNavActive(navHomeIcon, VectorIcons.Kind.HOME, navHomeTxt, "home".equals(currentTab));
        setNavActive(navSearchIcon, VectorIcons.Kind.SEARCH, navSearchTxt, "search".equals(currentTab));
        setNavActive(navLibraryIcon, VectorIcons.Kind.LIBRARY, navLibraryTxt, "library".equals(currentTab));
        setNavActive(navQueueIcon, VectorIcons.Kind.QUEUE, navQueueTxt, "queue".equals(currentTab));
    }

    private void setNavActive(ImageView ic, VectorIcons.Kind kind, TextView tx, boolean active) {
        ic.setImageDrawable(VectorIcons.make(kind, active ? ACCENT : FG_MUTED, dp(20)));
        tx.setTextColor(active ? FG_PRIMARY : FG_MUTED);
        tx.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    private void switchTab(String tab) {
        if (!"artist".equals(tab) && !"album".equals(tab)) {
            prevTabBeforeArtist = tab;
        }
        currentTab = tab;
        updateNavStyles();
        if (!"search".equals(tab)) hideKeyboard();

        searchBarWrap.setVisibility("search".equals(tab) ? View.VISIBLE : View.GONE);
        if (!"search".equals(tab)) searchArtistsWrap.setVisibility(View.GONE);
        moodScrollWrap.setVisibility("home".equals(tab) ? View.VISIBLE : View.GONE);
        libraryChipsWrap.setVisibility("library".equals(tab) ? View.VISIBLE : View.GONE);
        queueHeaderWrap.setVisibility("queue".equals(tab) ? View.VISIBLE : View.GONE);
        artistHeaderWrap.setVisibility("artist".equals(tab) ? View.VISIBLE : View.GONE);
        albumHeaderWrap.setVisibility("album".equals(tab) ? View.VISIBLE : View.GONE);

        boolean showPlaylistDetail = "library".equals(tab) && "playlist_detail".equals(currentLibMode);
        playlistDetailBar.setVisibility(showPlaylistDetail ? View.VISIBLE : View.GONE);

        boolean hideFilter = "queue".equals(tab) || "artist".equals(tab) || "album".equals(tab)
            || ("library".equals(tab) && ("playlists".equals(currentLibMode) || "offline".equals(currentLibMode)));
        filterRowWrap.setVisibility(hideFilter ? View.GONE : View.VISIBLE);
        if (hideFilter && filterExpanded) {
            filterExpanded = false;
            filterPanelCard.setVisibility(View.GONE);
            updateDynamicFilterUi();
        }

        if ("home".equals(tab)) {
            headerTitle.setText("Untuk Kamu");
            mainList.setAdapter(trackAdapter);
            if (visibleTracks.isEmpty()) loadDiscoverAsync();
            else hideState();
        } else if ("search".equals(tab)) {
            headerTitle.setText("Cari Musik");
            mainList.setAdapter(trackAdapter);
            if (visibleTracks.isEmpty()) {
                showState(VectorIcons.Kind.SEARCH, "Cari lagu atau artis",
                    "Ketik judul lagu, nama artis, atau album di kolom pencarian atas.", null, null);
            } else hideState();
            searchInput.requestFocus();
        } else if ("library".equals(tab)) {
            headerTitle.setText("Pustaka Kamu");
            openLibraryMode(currentLibMode);
        } else if ("queue".equals(tab)) {
            headerTitle.setText("Antrean");
            mainList.setAdapter(queueAdapter);
            refreshQueueAsync();
        }
    }

    private void activateSmartShuffleAiReshuffle() {
        shuffleMode = "smart_ai";
        int upcoming = RustBridge.reshuffleSmartQueue(System.currentTimeMillis());
        updateShuffleButtonUi();
        notifyQueueChanged();
        if ("queue".equals(currentTab)) refreshQueueAsync();
        Toast.makeText(this, "Smart Shuffle AI · " + upcoming + " antrean sesuai vibe", Toast.LENGTH_SHORT).show();
        io.execute(() -> {
            StandaloneClient.refillSmartShuffleTracks(
                getApplicationContext(), activeTrackTitle, activeTrackArtist, currentMood
            );
            notifyQueueChanged();
            if ("queue".equals(currentTab)) refreshQueueAsync();
        });
    }

    private void updateShuffleButtonUi() {
        if (npShuffleIcon != null) {
            if ("smart_ai".equals(shuffleMode)) {
                npShuffleIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.SPARKLE, ACCENT, dp(20)));
                if (npShuffleBadge != null) npShuffleBadge.setVisibility(View.VISIBLE);
            } else if ("normal".equals(shuffleMode)) {
                npShuffleIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.SHUFFLE, ACCENT, dp(20)));
                if (npShuffleBadge != null) npShuffleBadge.setVisibility(View.GONE);
            } else {
                npShuffleIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.SHUFFLE, FG_SECONDARY, dp(20)));
                if (npShuffleBadge != null) npShuffleBadge.setVisibility(View.GONE);
            }
        }
        updateQueueSmartAiUi(-1);
    }

    private void updateQueueSmartAiUi(int upcomingCount) {
        if (btnQueueSmartAi == null || queueSmartAiIcon == null || queueSmartAiTxt == null) return;
        boolean on = "smart_ai".equals(shuffleMode);
        if (on) {
            btnQueueSmartAi.setBackground(box(BG_EMERALD_MUTED, ACCENT, 8));
            queueSmartAiIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.SPARKLE, ACCENT, dp(14)));
            queueSmartAiTxt.setText(upcomingCount >= 0 ? ("Smart AI · " + upcomingCount) : "Smart AI · 10");
            queueSmartAiTxt.setTextColor(ACCENT);
            if (queueStatusHint != null) {
                queueStatusHint.setText("Smart Shuffle AI aktif · Batch " + (upcomingCount >= 0 ? upcomingCount : 10) + " lagu sesuai vibe & riwayatmu (hapus/putar = +1 baru)");
            }
        } else {
            btnQueueSmartAi.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
            queueSmartAiIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.SPARKLE, FG_SECONDARY, dp(14)));
            queueSmartAiTxt.setText("Smart AI");
            queueSmartAiTxt.setTextColor(FG_PRIMARY);
            if (queueStatusHint != null) {
                queueStatusHint.setText("Geser kiri hapus · Geser kanan Play Next · Seret grip urutkan");
            }
        }
    }

    private void updateOfflineButtonUi(String targetId, boolean isAlbum) {
        boolean saved = OfflineManager.get(getApplicationContext()).isPlaylistOffline(targetId);
        LinearLayout btn = isAlbum ? btnAlbumOffline : btnPlaylistOffline;
        ImageView ic = isAlbum ? albumOfflineIcon : playlistOfflineIcon;
        TextView tv = isAlbum ? albumOfflineTxt : playlistOfflineTxt;
        if (btn == null || ic == null || tv == null) return;
        if (saved) {
            btn.setBackground(box(BG_EMERALD_MUTED, ACCENT, 8));
            ic.setImageDrawable(VectorIcons.make(VectorIcons.Kind.OFFLINE_DONE, ACCENT, dp(15)));
            tv.setText("Offline");
            tv.setTextColor(ACCENT);
        } else {
            btn.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
            ic.setImageDrawable(VectorIcons.make(VectorIcons.Kind.DOWNLOAD, FG_PRIMARY, dp(15)));
            tv.setText("Offline");
            tv.setTextColor(FG_PRIMARY);
        }
    }

    private void handleOfflineToggle(String targetId, String title, String coverUrl, String rawTracksJson, boolean isAlbum) {
        if (targetId == null || targetId.isEmpty()) return;
        OfflineManager om = OfflineManager.get(getApplicationContext());
        if (om.isPlaylistOffline(targetId)) {
            long mb = Math.max(1L, om.getTotalOfflineBytes() / (1024L * 1024L));
            List<BottomSheetHelper.ActionItem> items = new ArrayList<>();
            items.add(new BottomSheetHelper.ActionItem(
                VectorIcons.Kind.TRASH, "Hapus dari Mode Offline",
                "Hapus unduhan lokal untuk menghemat penyimpanan HP",
                Color.parseColor("#EF4444"), false,
                () -> io.execute(() -> {
                    om.removePlaylistOffline(targetId);
                    uiSafe(() -> {
                        updateOfflineButtonUi(targetId, isAlbum);
                        Toast.makeText(this, "Unduhan offline dihapus", Toast.LENGTH_SHORT).show();
                        if ("library".equals(currentTab) && "offline".equals(currentLibMode)) loadOfflinePlaylistsAsync();
                    });
                })
            ));
            BottomSheetHelper.showActionSheet(
                this, title, "Tersimpan Offline · Total cache offline ~" + mb + " MB", coverUrl, items
            );
            return;
        }
        if (offlineDownloadBusy) {
            Toast.makeText(this, "Unduhan offline lain sedang berjalan...", Toast.LENGTH_SHORT).show();
            return;
        }
        JSONArray arr;
        try { arr = new JSONArray(rawTracksJson); } catch (Throwable t) { arr = new JSONArray(); }
        if (arr.length() == 0) {
            Toast.makeText(this, "Tidak ada lagu untuk diunduh", Toast.LENGTH_SHORT).show();
            return;
        }
        final JSONArray tracksToSave = arr;
        offlineDownloadBusy = true;
        TextView tv = isAlbum ? albumOfflineTxt : playlistOfflineTxt;
        if (tv != null) tv.setText("0/" + tracksToSave.length());
        Toast.makeText(this, "Mengunduh " + tracksToSave.length() + " lagu ke Mode Offline...", Toast.LENGTH_SHORT).show();

        downloadIo.execute(() -> {
            OfflineManager.DownloadReport rep = om.downloadPlaylistOffline(
                targetId, title, coverUrl, tracksToSave,
                (done, total, curTitle) -> uiSafe(() -> {
                    if (tv != null) tv.setText(done + "/" + total);
                    setSubtitle("Mengunduh offline (" + done + "/" + total + "): " + curTitle);
                })
            );
            offlineDownloadBusy = false;
            uiSafe(() -> {
                updateOfflineButtonUi(targetId, isAlbum);
                String msg = "Offline siap: " + rep.saved + "/" + rep.total + " lagu tersimpan";
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                setSubtitle(msg);
                if ("library".equals(currentTab) && "offline".equals(currentLibMode)) loadOfflinePlaylistsAsync();
            });
        });
    }

    private void openLibraryMode(String mode) {
        currentLibMode = mode;
        updateLibraryChips();
        boolean isPlaylistGrid = "playlists".equals(mode) || "offline".equals(mode);
        boolean isDetail = "playlist_detail".equals(mode);
        playlistDetailBar.setVisibility(isDetail ? View.VISIBLE : View.GONE);
        filterRowWrap.setVisibility(isPlaylistGrid ? View.GONE : View.VISIBLE);
        if (isPlaylistGrid && filterExpanded) {
            filterExpanded = false;
            filterPanelCard.setVisibility(View.GONE);
            updateDynamicFilterUi();
        }

        if ("playlists".equals(mode)) {
            activePlaylistOfflineOnly = false;
            mainList.setAdapter(playlistAdapter);
            loadPlaylistsLibraryAsync();
        } else if ("offline".equals(mode)) {
            activePlaylistOfflineOnly = true;
            mainList.setAdapter(playlistAdapter);
            loadOfflinePlaylistsAsync();
        } else {
            if (isDetail) {
                playlistDetailTitle.setText(activePlaylistName);
                updateOfflineButtonUi(activePlaylistId, false);
                if (btnPlaylistMore != null) {
                    btnPlaylistMore.setVisibility((activePlaylistIsSystem && !activePlaylistOfflineOnly) ? View.GONE : View.VISIBLE);
                }
            }
            mainList.setAdapter(trackAdapter);
            loadLibraryTracksAsync();
        }
    }

    private void loadOfflinePlaylistsAsync() {
        io.execute(() -> {
            OfflineManager om = OfflineManager.get(getApplicationContext());
            JSONArray pls = om.listOfflinePlaylists();
            long mb = om.getTotalOfflineBytes() / (1024L * 1024L);
            uiSafe(() -> {
                libraryPlaylists.clear();
                for (int i = 0; i < pls.length(); i++) {
                    JSONObject o = pls.optJSONObject(i);
                    if (o == null) continue;
                    libraryPlaylists.add(new PlaylistRow(
                        o.optString("id", ""),
                        o.optString("name", "Playlist Offline"),
                        o.optString("description", "Tersimpan offline"),
                        o.optString("coverUrl", ""),
                        o.optInt("trackCount", 0),
                        false,
                        false
                    ));
                }
                playlistAdapter.notifyDataSetChanged();
                if (libraryPlaylists.isEmpty()) {
                    showState(
                        VectorIcons.Kind.DOWNLOAD,
                        "Belum ada playlist Offline",
                        "Buka playlist lalu ketuk tombol Offline untuk mengunduh lagu agar bisa diputar tanpa internet.",
                        "Lihat Playlist",
                        () -> openLibraryMode("playlists")
                    );
                } else {
                    hideState();
                    setSubtitle("Mode Offline · " + libraryPlaylists.size() + " playlist · " + mb + " MB");
                }
            });
        });
    }

    private void openArtistPage(String artistName, String browseId) {
        if (artistName == null || artistName.trim().isEmpty()) return;
        activeArtistName = artistName.trim();
        activeArtistBrowseId = browseId != null ? browseId.trim() : "";
        switchTab("artist");
        headerTitle.setText("Artis");
        artistNameView.setText(activeArtistName);
        artistSubView.setText("Memuat profil & album...");
        artistAlbumsSection.setVisibility(View.GONE);
        artistAlbumsStrip.removeAllViews();
        mainList.setAdapter(trackAdapter);
        showState(VectorIcons.Kind.USER, "Memuat " + activeArtistName, "Mengambil lagu populer dan daftar album dari YouTube Music.", null, null);

        final String reqName = activeArtistName;
        final String reqBid = activeArtistBrowseId;
        io.execute(() -> {
            JSONObject prof = StandaloneClient.fetchArtistProfile(getApplicationContext(), reqName, reqBid);
            String realName = prof.optString("name", reqName);
            String realBid = prof.optString("browseId", reqBid);
            String sub = prof.optString("subtitle", "Artis · YouTube Music");
            String avatar = prof.optString("thumbnailUrl", "");
            JSONArray albums = prof.optJSONArray("albums");
            JSONArray tracks = prof.optJSONArray("tracks");
            String rustJson = RustBridge.ingestTracksJson(tracks != null ? tracks.toString() : "[]", "default", "all");

            uiSafe(() -> {
                if (!"artist".equals(currentTab)) return;
                activeArtistName = realName;
                activeArtistBrowseId = realBid;
                artistNameView.setText(realName);
                artistSubView.setText(sub);
                if (!avatar.isEmpty()) ArtworkLoader.load(artistAvatarView, avatar, dp(64));

                artistAlbumsStrip.removeAllViews();
                if (albums != null && albums.length() > 0) {
                    artistAlbumsSection.setVisibility(View.VISIBLE);
                    for (int i = 0; i < albums.length(); i++) {
                        JSONObject alb = albums.optJSONObject(i);
                        if (alb == null) continue;
                        String aBid = alb.optString("browseId", "");
                        String aTitle = alb.optString("title", "Album");
                        String aSub = alb.optString("subtitle", "");
                        String aCover = alb.optString("coverUrl", "");

                        LinearLayout card = new LinearLayout(this);
                        card.setOrientation(LinearLayout.VERTICAL);
                        card.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 8));
                        card.setPadding(dp(8), dp(8), dp(8), dp(8));
                        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(dp(118), ViewGroup.LayoutParams.WRAP_CONTENT);
                        clp.rightMargin = dp(8);
                        card.setLayoutParams(clp);
                        card.setOnClickListener(v -> openAlbumPage(aBid, aTitle, realName, aCover));

                        ImageView cov = new ImageView(this);
                        cov.setScaleType(ImageView.ScaleType.CENTER_CROP);
                        cov.setBackgroundColor(BG_CARD);
                        ArtworkLoader.applyRoundedOutline(cov, dp(6));
                        if (!aCover.isEmpty()) ArtworkLoader.load(cov, aCover, dp(102));
                        card.addView(cov, new LinearLayout.LayoutParams(dp(102), dp(102)));

                        TextView tTv = new TextView(this);
                        tTv.setText(aTitle);
                        tTv.setTextColor(FG_PRIMARY);
                        tTv.setTextSize(12);
                        tTv.setTypeface(Typeface.DEFAULT_BOLD);
                        tTv.setMaxLines(1);
                        tTv.setEllipsize(TextUtils.TruncateAt.END);
                        tTv.setPadding(0, dp(6), 0, 0);
                        card.addView(tTv);

                        TextView sTv = new TextView(this);
                        sTv.setText(aSub.isEmpty() ? "Album" : aSub);
                        sTv.setTextColor(FG_SECONDARY);
                        sTv.setTextSize(10);
                        sTv.setMaxLines(1);
                        sTv.setEllipsize(TextUtils.TruncateAt.END);
                        card.addView(sTv);

                        artistAlbumsStrip.addView(card);
                    }
                } else {
                    artistAlbumsSection.setVisibility(View.GONE);
                }

                parseTrackListResponse(rustJson);
                if (visibleTracks.isEmpty()) {
                    showState(VectorIcons.Kind.MUSIC_NOTE, "Lagu artis belum tersedia", "Coba cari nama artis secara manual di tab Cari.", "Kembali", () -> switchTab(prevTabBeforeArtist));
                } else {
                    hideState();
                }
            });
        });
    }

    private void openAlbumPage(String browseId, String albumTitle, String artistName, String coverUrl) {
        if (browseId == null || browseId.isEmpty()) return;
        activeAlbumBrowseId = browseId;
        activeAlbumTitle = albumTitle != null ? albumTitle : "Album";
        activeAlbumCover = coverUrl != null ? coverUrl : "";
        if (artistName != null && !artistName.isEmpty()) activeArtistName = artistName;
        switchTab("album");
        headerTitle.setText("Album");
        albumTitleView.setText(activeAlbumTitle);
        albumArtistView.setText(activeArtistName);
        if (!activeAlbumCover.isEmpty()) ArtworkLoader.load(albumCoverView, activeAlbumCover, dp(64));
        updateOfflineButtonUi("alb:" + activeAlbumBrowseId, true);
        mainList.setAdapter(trackAdapter);
        showState(VectorIcons.Kind.DISC, "Memuat album...", "Mengambil daftar lagu resmi dari YouTube Music.", null, null);

        io.execute(() -> {
            JSONObject alb = StandaloneClient.fetchAlbumDetail(
                getApplicationContext(), browseId, activeAlbumTitle, activeArtistName, activeAlbumCover
            );
            JSONArray trs = alb.optJSONArray("tracks");
            String rawArr = trs != null ? trs.toString() : "[]";
            activeAlbumRawTracksJson = rawArr;
            String rustJson = RustBridge.ingestTracksJson(rawArr, "default", "all");
            uiSafe(() -> {
                if (!"album".equals(currentTab)) return;
                parseTrackListResponse(rustJson);
                if (visibleTracks.isEmpty()) {
                    showState(VectorIcons.Kind.DISC, "Daftar lagu album kosong", "Album ini tidak mengembalikan track yang dapat diputar.", "Kembali", () -> openArtistPage(activeArtistName, activeArtistBrowseId));
                } else {
                    hideState();
                    albumArtistView.setText(activeArtistName + " · " + visibleTracks.size() + " lagu");
                }
            });
        });
    }

    private void renderSearchArtistsStrip(JSONArray artists) {
        searchArtistsStrip.removeAllViews();
        if (artists == null || artists.length() == 0 || !"search".equals(currentTab)) {
            searchArtistsWrap.setVisibility(View.GONE);
            return;
        }
        for (int i = 0; i < artists.length(); i++) {
            JSONObject a = artists.optJSONObject(i);
            if (a == null) continue;
            String bid = a.optString("browseId", "");
            String name = a.optString("name", "");
            String sub = a.optString("subtitle", "Artis");
            String img = a.optString("thumbnailUrl", "");
            if (name.isEmpty()) continue;

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackground(box(BG_SURFACE, BORDER_SUBTLE, 10));
            card.setPadding(dp(10), dp(8), dp(12), dp(8));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.rightMargin = dp(8);
            card.setLayoutParams(clp);
            card.setOnClickListener(v -> openArtistPage(name, bid));

            ImageView av = new ImageView(this);
            av.setScaleType(ImageView.ScaleType.CENTER_CROP);
            av.setBackground(box(BG_CARD, 0, 20));
            ArtworkLoader.applyRoundedOutline(av, dp(20));
            if (!img.isEmpty()) ArtworkLoader.load(av, img, dp(40));
            LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(40), dp(40));
            avLp.rightMargin = dp(10);
            card.addView(av, avLp);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView nTv = new TextView(this);
            nTv.setText(name);
            nTv.setTextColor(FG_PRIMARY);
            nTv.setTextSize(13);
            nTv.setTypeface(Typeface.DEFAULT_BOLD);
            nTv.setMaxLines(1);
            TextView sTv = new TextView(this);
            sTv.setText(sub);
            sTv.setTextColor(FG_SECONDARY);
            sTv.setTextSize(11);
            sTv.setMaxLines(1);
            col.addView(nTv);
            col.addView(sTv);
            card.addView(col);

            ImageView chv = new ImageView(this);
            chv.setImageDrawable(VectorIcons.make(VectorIcons.Kind.CHEVRON_RIGHT, FG_MUTED, dp(14)));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(dp(14), dp(14));
            rlp.leftMargin = dp(8);
            card.addView(chv, rlp);

            searchArtistsStrip.addView(card);
        }
        searchArtistsWrap.setVisibility(searchArtistsStrip.getChildCount() > 0 ? View.VISIBLE : View.GONE);
    }

    private void reloadCurrentTab() {
        if ("library".equals(currentTab)) {
            if ("playlists".equals(currentLibMode)) loadPlaylistsLibraryAsync();
            else loadLibraryTracksAsync();
        } else if ("search".equals(currentTab)) {
            String q = searchInput.getText().toString().trim();
            if (!q.isEmpty()) searchAsync(q);
        } else if ("home".equals(currentTab)) {
            loadDiscoverAsync();
        }
    }

    private void loadPlaylistsLibraryAsync() {
        io.execute(() -> {
            SupabaseMusicRepo db = SupabaseMusicRepo.get(getApplicationContext());
            int likedCount = db.getLikedTrackCount();
            JSONArray pls = db.listPlaylists();
            String err = db.getLastError();
            uiSafe(() -> {
                libraryPlaylists.clear();
                libraryPlaylists.add(new PlaylistRow("_liked_", "Lagu Disukai", "Koleksi favoritmu", "", likedCount, true, true));
                for (int i = 0; i < pls.length(); i++) {
                    JSONObject o = pls.optJSONObject(i);
                    if (o == null) continue;
                    libraryPlaylists.add(new PlaylistRow(
                        o.optString("id", ""),
                        o.optString("name", "Playlist"),
                        o.optString("description", ""),
                        o.optString("coverUrl", ""),
                        o.optInt("trackCount", 0),
                        false,
                        o.optBoolean("isSystem", false)
                    ));
                }
                playlistAdapter.notifyDataSetChanged();
                if (!err.isEmpty() && libraryPlaylists.size() <= 1) {
                    showState(VectorIcons.Kind.LIBRARY, "Gagal memuat playlist Supabase", err, "Coba Lagi", this::loadPlaylistsLibraryAsync);
                } else {
                    hideState();
                }
            });
        });
    }

    private void loadLibraryTracksAsync() {
        setSubtitle(activePlaylistOfflineOnly ? "Memuat playlist Offline..." : "Memuat pustaka Supabase...");
        io.execute(() -> {
            OfflineManager om = OfflineManager.get(getApplicationContext());
            SupabaseMusicRepo db = SupabaseMusicRepo.get(getApplicationContext());
            String raw;
            String err = "";
            if ("playlist_detail".equals(currentLibMode) && !activePlaylistId.isEmpty()) {
                if (activePlaylistOfflineOnly) {
                    raw = om.getOfflinePlaylistTracksJson(activePlaylistId);
                } else {
                    StandaloneClient.syncTasteProfile(getApplicationContext(), false);
                    raw = db.queryPlaylistTracksJson(activePlaylistId);
                    err = db.getLastError();
                    if ((raw == null || raw.length() <= 2) && om.isPlaylistOffline(activePlaylistId)) {
                        raw = om.getOfflinePlaylistTracksJson(activePlaylistId);
                        err = "";
                    }
                }
                activePlaylistRawTracksJson = raw != null ? raw : "[]";
            } else {
                StandaloneClient.syncTasteProfile(getApplicationContext(), false);
                raw = db.queryTracksJson(currentLibMode, null);
                err = db.getLastError();
            }
            String sorted = RustBridge.ingestTracksJson(raw, currentSort, currentYear);
            final String fErr = err;
            String label = "playlist_detail".equals(currentLibMode) ? activePlaylistName
                : ("liked".equals(currentLibMode) ? "Lagu Disukai"
                : ("recent".equals(currentLibMode) ? "Baru Diputar" : "Semua Lagu Supabase"));
            uiSafe(() -> {
                parseTrackListResponse(sorted);
                if ("playlist_detail".equals(currentLibMode)) {
                    updateOfflineButtonUi(activePlaylistId, false);
                }
                if (!fErr.isEmpty() && visibleTracks.isEmpty()) {
                    setSubtitle("Supabase error");
                    showState(VectorIcons.Kind.LIBRARY, "Koneksi Supabase bermasalah", fErr, "Coba Lagi", this::loadLibraryTracksAsync);
                } else if (visibleTracks.isEmpty()) {
                    setSubtitle(label + " · 0 lagu");
                    boolean hasFilter = !"all".equals(currentYear);
                    showState(
                        VectorIcons.Kind.MUSIC_NOTE,
                        hasFilter ? "Tidak ada lagu di era ini" : (label + " masih kosong"),
                        hasFilter ? "Coba reset filter tahun untuk melihat semua lagu di daftar ini." : "Tambahkan lagu dari Home atau Cari untuk mengisi daftar ini.",
                        hasFilter ? "Reset Filter" : "Buka Cari",
                        hasFilter ? () -> { currentYear = "all"; updateDynamicFilterUi(); loadLibraryTracksAsync(); } : () -> switchTab("search")
                    );
                } else {
                    hideState();
                    String hint = activePlaylistOfflineOnly
                        ? " · Tersedia offline tanpa internet"
                        : ("playlist_detail".equals(currentLibMode) ? " · Geser kiri hapus, kanan antrean" : "");
                    setSubtitle(label + " · " + visibleTracks.size() + " lagu" + hint);
                }
            });
        });
    }

    private void showPlaylistOptionsSheet(PlaylistRow pr) {
        if (pr == null || pr.isLikedShortcut) return;
        boolean inOfflineView = "offline".equals(currentLibMode) || activePlaylistOfflineOnly;
        List<BottomSheetHelper.ActionItem> items = new ArrayList<>();
        if (!"playlist_detail".equals(currentLibMode)) {
            items.add(new BottomSheetHelper.ActionItem(
                VectorIcons.Kind.PLAY,
                "Buka Playlist",
                pr.trackCount + " lagu",
                FG_PRIMARY,
                false,
                () -> {
                    activePlaylistId = pr.id;
                    activePlaylistName = pr.name;
                    activePlaylistCover = pr.coverUrl;
                    activePlaylistIsSystem = pr.isSystem;
                    activePlaylistOfflineOnly = "offline".equals(currentLibMode);
                    openLibraryMode("playlist_detail");
                }
            ));
        }
        if (inOfflineView) {
            items.add(new BottomSheetHelper.ActionItem(
                VectorIcons.Kind.TRASH,
                "Hapus dari Mode Offline",
                "Hapus file audio offline dari penyimpanan HP",
                Color.parseColor("#EF4444"),
                false,
                () -> io.execute(() -> {
                    OfflineManager.get(getApplicationContext()).removePlaylistOffline(pr.id);
                    uiSafe(() -> {
                        Toast.makeText(this, "Unduhan offline \"" + pr.name + "\" dihapus", Toast.LENGTH_SHORT).show();
                        if ("playlist_detail".equals(currentLibMode)) openLibraryMode("offline");
                        else loadOfflinePlaylistsAsync();
                    });
                })
            ));
        } else if (!pr.isSystem) {
            items.add(new BottomSheetHelper.ActionItem(
                VectorIcons.Kind.TRASH,
                "Hapus Playlist",
                "Hapus permanen playlist ini dari akunmu di Supabase",
                Color.parseColor("#EF4444"),
                false,
                () -> confirmDeletePlaylist(pr.id, pr.name, pr.coverUrl)
            ));
        }
        if (items.isEmpty()) return;
        BottomSheetHelper.showActionSheet(
            this,
            pr.name,
            (pr.isSystem ? "Playlist Bawaan" : "Playlist Kamu") + " · " + pr.trackCount + " lagu",
            pr.coverUrl,
            items
        );
    }

    private void confirmDeletePlaylist(String playlistId, String playlistName, String coverUrl) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(2), dp(4), dp(2), dp(4));

        TextView msg = new TextView(this);
        msg.setText("Playlist \"" + playlistName + "\" beserta daftar lagunya akan dihapus permanen dari akunmu di Supabase dan cache offline perangkat ini.");
        msg.setTextColor(FG_SECONDARY);
        msg.setTextSize(13);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.bottomMargin = dp(18);
        body.addView(msg, mlp);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        final Dialog[] dlgRef = new Dialog[1];

        Button cancelBtn = BottomSheetHelper.styleSecondaryButton(this, "Batal");
        cancelBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        clp.rightMargin = dp(8);
        btns.addView(cancelBtn, clp);

        Button delBtn = BottomSheetHelper.stylePrimaryButton(this, "Hapus Playlist");
        delBtn.setBackground(box(Color.parseColor("#991B1B"), Color.parseColor("#EF4444"), 8));
        delBtn.setTextColor(FG_PRIMARY);
        delBtn.setOnClickListener(v -> {
            delBtn.setEnabled(false);
            delBtn.setText("Menghapus...");
            io.execute(() -> {
                SupabaseMusicRepo db = SupabaseMusicRepo.get(getApplicationContext());
                boolean ok = db.deletePlaylist(playlistId);
                String err = db.getLastError();
                uiSafe(() -> {
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    if (ok) {
                        Toast.makeText(this, "Playlist \"" + playlistName + "\" dihapus", Toast.LENGTH_SHORT).show();
                        if ("library".equals(currentTab)) {
                            if ("playlist_detail".equals(currentLibMode) && playlistId.equals(activePlaylistId)) {
                                activePlaylistId = "";
                                activePlaylistName = "";
                                openLibraryMode("playlists");
                            } else if ("playlists".equals(currentLibMode)) {
                                loadPlaylistsLibraryAsync();
                            } else if ("offline".equals(currentLibMode)) {
                                loadOfflinePlaylistsAsync();
                            }
                        }
                    } else {
                        Toast.makeText(this, err.isEmpty() ? "Gagal menghapus playlist" : err, Toast.LENGTH_SHORT).show();
                    }
                });
            });
        });
        btns.addView(delBtn, new LinearLayout.LayoutParams(0, dp(44), 1f));
        body.addView(btns);

        dlgRef[0] = BottomSheetHelper.showCustomSheet(this, "Hapus Playlist?", playlistName, body);
    }

    private void promptCreatePlaylist(String trackIdToAdd) {
        SupabaseMusicRepo repo = SupabaseMusicRepo.get(getApplicationContext());
        String sub = repo.isLoggedIn()
            ? "Disimpan ke akun @" + repo.getActiveUsername() + " (Supabase)"
            : "Disimpan di pustaka tamu Supabase (login agar terpisah per akun)";
        BottomSheetHelper.showInputSheet(
            this,
            "Buat Playlist Baru",
            sub,
            "Nama playlist baru...",
            "",
            "Simpan",
            name -> io.execute(() -> {
                SupabaseMusicRepo db = SupabaseMusicRepo.get(getApplicationContext());
                String pid = db.createPlaylist(name.isEmpty() ? "Playlist Saya" : name);
                if (!pid.isEmpty() && trackIdToAdd != null && !trackIdToAdd.isEmpty()) {
                    db.addTrackToPlaylist(pid, trackIdToAdd);
                }
                uiSafe(() -> {
                    Toast.makeText(this, !pid.isEmpty() ? "Playlist tersimpan di Supabase" : "Gagal simpan playlist", Toast.LENGTH_SHORT).show();
                    if ("library".equals(currentTab) && "playlists".equals(currentLibMode)) loadPlaylistsLibraryAsync();
                });
            })
        );
    }

    private void promptSaveQueueAsPlaylist() {
        BottomSheetHelper.showInputSheet(
            this,
            "Simpan Antrean Jadi Playlist",
            "Semua lagu di antrean saat ini akan disimpan ke akun aktif",
            "Nama playlist antrean...",
            "Antrean Saya",
            "Simpan",
            name -> io.execute(() -> {
                String qTracks = RustBridge.getQueueTracksJson();
                String pid = SupabaseMusicRepo.get(getApplicationContext()).saveJsonTracksAsPlaylist(
                    name.isEmpty() ? "Playlist Antrean" : name, qTracks
                );
                uiSafe(() -> Toast.makeText(this, !pid.isEmpty() ? "Antrean disimpan ke Playlist Supabase" : "Gagal simpan", Toast.LENGTH_SHORT).show());
            })
        );
    }

    private void showAddToPlaylistDialog(String trackId) {
        io.execute(() -> {
            JSONArray pls = SupabaseMusicRepo.get(getApplicationContext()).listPlaylists();
            uiSafe(() -> {
                List<BottomSheetHelper.ActionItem> items = new ArrayList<>();
                items.add(new BottomSheetHelper.ActionItem(
                    VectorIcons.Kind.PLUS,
                    "Buat Playlist Baru",
                    "Tambahkan lagu ini langsung ke playlist baru",
                    ACCENT,
                    false,
                    () -> promptCreatePlaylist(trackId)
                ));
                for (int i = 0; i < pls.length(); i++) {
                    JSONObject o = pls.optJSONObject(i);
                    if (o == null) continue;
                    String pid = o.optString("id", "");
                    String pname = o.optString("name", "Playlist");
                    int count = o.optInt("trackCount", 0);
                    items.add(new BottomSheetHelper.ActionItem(
                        VectorIcons.Kind.MUSIC_NOTE,
                        pname,
                        count + " lagu",
                        FG_PRIMARY,
                        false,
                        () -> io.execute(() -> {
                            SupabaseMusicRepo.get(getApplicationContext()).addTrackToPlaylist(pid, trackId);
                            uiSafe(() -> Toast.makeText(this, "Ditambahkan ke " + pname, Toast.LENGTH_SHORT).show());
                        })
                    ));
                }
                BottomSheetHelper.showActionSheet(
                    this,
                    "Tambah ke Playlist",
                    "Pilih playlist tujuan di Supabase",
                    null,
                    items
                );
            });
        });
    }

    private void sendServiceAction(String action, String extraKey, int extraVal, boolean asForeground) {
        Intent i = new Intent(this, MusicPlaybackService.class);
        i.setAction(action);
        i.putExtra("asForeground", asForeground);
        if (extraKey != null) i.putExtra(extraKey, extraVal);
        try {
            if (asForeground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {}
    }

    private void loadDiscoverAsync() {
        setSubtitle("Memuat " + currentMood + "...");
        if (visibleTracks.isEmpty()) {
            showState(VectorIcons.Kind.MUSIC_NOTE, "Memuat rekomendasi...", "Menghitung peringkat selera dan mengambil lagu terbaru.", null, null);
        }
        io.execute(() -> {
            StandaloneClient.FetchResult res = StandaloneClient.fetchDiscover(
                getApplicationContext(), pcServerUrl, standaloneOnly, currentMood, currentSort, currentYear
            );
            String winApp = (!standaloneOnly) ? StandaloneClient.fetchWindowsActiveApp(pcServerUrl) : "";
            uiSafe(() -> {
                parseTrackListResponse(res.json);
                String note = res.modeLabel + (winApp.isEmpty() ? "" : (" · Win: " + winApp));
                if (visibleTracks.isEmpty()) {
                    setSubtitle(note);
                    showState(VectorIcons.Kind.FILTER, "Tidak ada lagu yang cocok",
                        "Filter era saat ini menyaring semua lagu pada kategori ini.",
                        "Reset Filter", () -> { currentSort = "trend"; currentYear = "all"; updateDynamicFilterUi(); loadDiscoverAsync(); });
                } else {
                    hideState();
                    setSubtitle(note + " · " + visibleTracks.size());
                }
            });
        });
    }

    private void searchAsync(String query) {
        setSubtitle("Mencari \"" + query + "\" di YouTube Music...");
        searchArtistsWrap.setVisibility(View.GONE);
        showState(VectorIcons.Kind.SEARCH, "Mencari \"" + query + "\"", "Mengambil artis dan lagu dari YouTube Music dan Supabase.", null, null);
        io.execute(() -> {
            StandaloneClient.recordSearchHabit(getApplicationContext(), query, "");
            JSONArray matchedArtists = StandaloneClient.scrapeYouTubeMusicArtists(query, 5);
            StandaloneClient.FetchResult res = StandaloneClient.search(
                getApplicationContext(), pcServerUrl, standaloneOnly, query, currentSort, currentYear
            );
            uiSafe(() -> {
                renderSearchArtistsStrip(matchedArtists);
                parseTrackListResponse(res.json);
                if (visibleTracks.isEmpty() && (matchedArtists == null || matchedArtists.length() == 0)) {
                    setSubtitle("0 hasil");
                    showState(VectorIcons.Kind.SEARCH, "Lagu atau artis tidak ditemukan",
                        "Coba kata kunci lain atau ubah filter tahun.",
                        "Reset Filter", () -> { currentYear = "all"; updateDynamicFilterUi(); searchAsync(query); });
                } else {
                    hideState();
                    setSubtitle(visibleTracks.size() + " lagu" + (matchedArtists != null && matchedArtists.length() > 0 ? (" · " + matchedArtists.length() + " artis") : "") + " · " + res.modeLabel);
                }
            });
        });
    }

    private void parseTrackListResponse(String raw) {
        try {
            JSONObject obj = new JSONObject(raw);
            JSONArray arr = obj.optJSONArray("tracks");
            if (arr == null) arr = obj.optJSONArray("featured");
            visibleTracks.clear();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject t = arr.getJSONObject(i);
                    String vid = t.optString("videoId", "");
                    String id = t.optString("id", "");
                    if (vid.isEmpty() && id.startsWith("yt:")) vid = id.substring(3);
                    String thumb = t.optString("thumbnailUrl", "");
                    if (thumb.isEmpty() && !vid.isEmpty()) {
                        thumb = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
                    }
                    visibleTracks.add(new TrackRow(
                        id,
                        t.optString("title"),
                        t.optString("artist"),
                        thumb,
                        t.optInt("releaseYear", 0),
                        t.optString("trendLabel", ""),
                        t.optString("matchReason", ""),
                        t.optInt("durationSec", 0),
                        t.optBoolean("isLiked", false)
                    ));
                }
            }
            trackAdapter.notifyDataSetChanged();
        } catch (Throwable t) {
            setSubtitle("Parse error: " + t.getMessage());
        }
    }

    private void refreshQueueAsync() {
        io.execute(() -> {
            String raw = RustBridge.getQueueJson();
            uiSafe(() -> {
                queueRows.clear();
                int upcomingCount = 0;
                boolean needsRefill = false;
                try {
                    JSONObject obj = new JSONObject(raw);
                    String sm = obj.optString("shuffleMode", shuffleMode);
                    if (!sm.isEmpty()) shuffleMode = sm;
                    upcomingCount = obj.optInt("upcomingCount", 0);
                    needsRefill = obj.optBoolean("needsSmartRefill", false);
                    JSONObject cur = obj.optJSONObject("currentTrack");
                    if (cur != null) {
                        queueRows.add(new QueueRow(-1, cur.optString("title"), cur.optString("artist"),
                            resolveThumb(cur), "SEDANG DIPUTAR", true));
                    }
                    appendQueueSection(obj.optJSONArray("priorityUpcoming"), "PLAY NEXT");
                    appendQueueSection(obj.optJSONArray("contextUpcoming"), "");
                } catch (Throwable ignored) {}
                updateQueueSmartAiUi(upcomingCount);
                queueAdapter.notifyDataSetChanged();
                if ("queue".equals(currentTab)) {
                    if (queueRows.isEmpty()) {
                        showState(VectorIcons.Kind.QUEUE, "Antrean masih kosong",
                            "Putar sebuah lagu atau geser lagu ke kanan untuk menambahkannya ke antrean.",
                            "Buka Home", () -> switchTab("home"));
                    } else {
                        hideState();
                    }
                }
                if (needsRefill && "smart_ai".equals(shuffleMode)) {
                    downloadIo.execute(() -> {
                        int added = StandaloneClient.refillSmartShuffleTracks(
                            getApplicationContext(), activeTrackTitle, activeTrackArtist, currentMood
                        );
                        if (added > 0 && "queue".equals(currentTab)) refreshQueueAsync();
                    });
                }
            });
        });
    }

    private String resolveThumb(JSONObject t) {
        String th = t.optString("thumbnailUrl", "");
        if (!th.isEmpty()) return th;
        String id = t.optString("id", "");
        String vid = t.optString("videoId", "");
        if (vid.isEmpty() && id.startsWith("yt:")) vid = id.substring(3);
        return !vid.isEmpty() ? ("https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg") : "";
    }

    private void appendQueueSection(JSONArray arr, String badge) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject entry = arr.optJSONObject(i);
            if (entry == null) continue;
            JSONObject t = entry.optJSONObject("track");
            if (t == null) continue;
            String autoTag = "smart_ai".equals(shuffleMode) ? "SMART AI" : "AUTOPLAY";
            String tag = entry.optBoolean("isAutoplay", false) ? autoTag : badge;
            queueRows.add(new QueueRow(entry.optInt("index", -1), t.optString("title"),
                t.optString("artist"), resolveThumb(t), tag, false));
        }
    }

    private void loadLyricsAsync(String trackId, String title, String artist) {
        if (trackId.equals(loadedLyricsTrackId) && !lyricLines.isEmpty()) return;
        loadedLyricsTrackId = trackId;
        npLyricsToggleHint.setText("Mengambil lirik tersinkronisasi...");
        io.execute(() -> {
            String raw = StandaloneClient.fetchLyricsStandalone(getApplicationContext(), trackId, title, artist);
            uiSafe(() -> {
                lyricLines.clear();
                lyricTimesMs.clear();
                activeLyricIdx = -1;
                try {
                    JSONObject obj = new JSONObject(raw);
                    JSONArray lines = obj.optJSONArray("lines");
                    if (lines != null && lines.length() > 0) {
                        for (int i = 0; i < lines.length(); i++) {
                            JSONObject l = lines.getJSONObject(i);
                            lyricLines.add(l.optString("text"));
                            lyricTimesMs.add(l.optLong("timeMs", 0));
                        }
                    } else {
                        String plain = obj.optString("plain", "");
                        if (!plain.isEmpty()) {
                            for (String ln : plain.split("\n")) {
                                lyricLines.add(ln);
                                lyricTimesMs.add(0L);
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                lyricAdapter.notifyDataSetChanged();
                npLyricsToggleHint.setText(lyricLines.isEmpty() ? "Lirik belum tersedia untuk lagu ini." : "Ketuk baris lirik untuk melompat");
            });
        });
    }

    private void toggleLikeTrack(TrackRow tr, View animateTarget) {
        if (animateTarget != null) {
            animateTarget.setScaleX(0.75f);
            animateTarget.setScaleY(0.75f);
            animateTarget.animate().scaleX(1.15f).scaleY(1.15f).setDuration(110)
                .withEndAction(() -> animateTarget.animate().scaleX(1f).scaleY(1f).setDuration(100).start())
                .start();
        }
        io.execute(() -> {
            boolean liked = SupabaseMusicRepo.get(getApplicationContext()).toggleLike(tr.id);
            StandaloneClient.syncTasteProfile(getApplicationContext(), true);
            uiSafe(() -> {
                tr.isLiked = liked;
                if (!liked && "library".equals(currentTab) && "liked".equals(currentLibMode)) {
                    visibleTracks.remove(tr);
                }
                trackAdapter.notifyDataSetChanged();
                Toast.makeText(this, liked ? "Disukai & memperbarui algoritma selera" : "Dihapus dari Disukai", Toast.LENGTH_SHORT).show();
            });
        });
    }

    private void removeTrackFromCurrentPlaylist(int pos, TrackRow tr) {
        if (activePlaylistId == null || activePlaylistId.isEmpty()) return;
        final String pid = activePlaylistId;
        io.execute(() -> {
            boolean ok = SupabaseMusicRepo.get(getApplicationContext()).removeTrackFromPlaylist(pid, tr.id);
            uiSafe(() -> {
                if (ok) {
                    visibleTracks.remove(tr);
                    trackAdapter.notifyDataSetChanged();
                    setSubtitle(activePlaylistName + " · " + visibleTracks.size() + " lagu");
                    Toast.makeText(this, "Dihapus dari " + activePlaylistName, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "Gagal menghapus lagu dari playlist", Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    private void showQueueActionsDialog(QueueRow qr) {
        List<BottomSheetHelper.ActionItem> items = new ArrayList<>();
        if (qr.queueIndex >= 0) {
            items.add(new BottomSheetHelper.ActionItem(
                VectorIcons.Kind.PLAY_NEXT, "Jadikan Play Next (Paling Atas)",
                () -> io.execute(() -> { RustBridge.promoteQueueItem(qr.queueIndex); notifyQueueChanged(); refreshQueueAsync(); })
            ));
            if (qr.queueIndex > 1) {
                items.add(new BottomSheetHelper.ActionItem(
                    VectorIcons.Kind.DRAG_HANDLE, "Geser Naik Satu Posisi",
                    () -> io.execute(() -> { RustBridge.moveQueueItem(qr.queueIndex, qr.queueIndex - 1); notifyQueueChanged(); refreshQueueAsync(); })
                ));
            }
            items.add(new BottomSheetHelper.ActionItem(
                VectorIcons.Kind.DRAG_HANDLE, "Geser Turun Satu Posisi",
                () -> io.execute(() -> { RustBridge.moveQueueItem(qr.queueIndex, qr.queueIndex + 1); notifyQueueChanged(); refreshQueueAsync(); })
            ));
            items.add(new BottomSheetHelper.ActionItem(
                VectorIcons.Kind.TRASH, "Hapus dari Antrean", true,
                () -> io.execute(() -> { RustBridge.removeQueueItem(qr.queueIndex); notifyQueueChanged(); refreshQueueAsync(); })
            ));
        }
        items.add(new BottomSheetHelper.ActionItem(
            VectorIcons.Kind.PLUS, "Simpan Antrean Jadi Playlist",
            this::promptSaveQueueAsPlaylist
        ));
        BottomSheetHelper.showActionSheet(this, qr.title, qr.artist, qr.thumbUrl, items);
    }

    private void showTrackActionsDialog(int index, TrackRow tr) {
        boolean inPlaylist = "library".equals(currentTab) && "playlist_detail".equals(currentLibMode);
        List<BottomSheetHelper.ActionItem> items = new ArrayList<>();
        items.add(new BottomSheetHelper.ActionItem(
            VectorIcons.Kind.PLAY, "Putar Sekarang",
            () -> sendServiceAction(MusicPlaybackService.ACTION_PLAY_INDEX, "index", index, true)
        ));
        items.add(new BottomSheetHelper.ActionItem(
            VectorIcons.Kind.PLAY_NEXT, "Putar Berikutnya (Play Next)",
            () -> {
                io.execute(() -> { RustBridge.addLastTrackToQueue(index, true); notifyQueueChanged(); });
                Toast.makeText(this, "Akan diputar berikutnya", Toast.LENGTH_SHORT).show();
            }
        ));
        items.add(new BottomSheetHelper.ActionItem(
            VectorIcons.Kind.QUEUE, "Tambah ke Antrean",
            () -> {
                io.execute(() -> { RustBridge.addLastTrackToQueue(index, false); notifyQueueChanged(); });
                Toast.makeText(this, "Ditambahkan ke antrean", Toast.LENGTH_SHORT).show();
            }
        ));
        items.add(new BottomSheetHelper.ActionItem(
            tr.isLiked ? VectorIcons.Kind.HEART_FILLED : VectorIcons.Kind.HEART_OUTLINE,
            tr.isLiked ? "Hapus dari Disukai" : "Sukai Lagu",
            "",
            tr.isLiked ? ACCENT : FG_PRIMARY,
            false,
            () -> toggleLikeTrack(tr, null)
        ));
        items.add(new BottomSheetHelper.ActionItem(
            VectorIcons.Kind.PLUS, "Tambah ke Playlist",
            () -> showAddToPlaylistDialog(tr.id)
        ));
        if (tr.artist != null && !tr.artist.isEmpty() && !"Unknown Artist".equals(tr.artist)) {
            items.add(new BottomSheetHelper.ActionItem(
                VectorIcons.Kind.USER, "Lihat Artis: " + tr.artist,
                "Putar lagu populer & jelajahi album artis ini",
                FG_PRIMARY, false,
                () -> openArtistPage(tr.artist, "")
            ));
        }
        if (inPlaylist) {
            items.add(new BottomSheetHelper.ActionItem(
                VectorIcons.Kind.TRASH, "Hapus dari Playlist Ini", true,
                () -> removeTrackFromCurrentPlaylist(index, tr)
            ));
        }
        BottomSheetHelper.showActionSheet(this, tr.title, tr.artist, tr.thumbUrl, items);
    }

    private void showSleepDialog() {
        String[] opts = {"5 Menit", "15 Menit", "30 Menit", "45 Menit", "60 Menit", "Akhir Lagu Ini", "Matikan Sleep Timer"};
        int[] mins = {5, 15, 30, 45, 60, -1, 0};
        List<BottomSheetHelper.ActionItem> items = new ArrayList<>();
        for (int i = 0; i < opts.length; i++) {
            final int m = mins[i];
            final String label = opts[i];
            boolean isOffOpt = (m == 0);
            boolean selected = (m == -1 && "end_of_track".equals(activeSleepMode))
                || (isOffOpt && "off".equals(activeSleepMode));
            items.add(new BottomSheetHelper.ActionItem(
                VectorIcons.Kind.MOON,
                label,
                m == -1 ? "Berhenti tepat setelah lagu ini selesai" : (isOffOpt ? "Nonaktifkan timer tidur" : "Fade-out halus 5 detik sebelum pause"),
                isOffOpt ? FG_SECONDARY : FG_PRIMARY,
                selected,
                () -> {
                    long now = System.currentTimeMillis();
                    if (m == -1) RustBridge.setSleepTimer(0, true, now);
                    else RustBridge.setSleepTimer(m, false, now);
                    sendServiceAction(MusicPlaybackService.ACTION_SLEEP_UPDATED, null, 0, false);
                    Toast.makeText(this, "Sleep Timer: " + label, Toast.LENGTH_SHORT).show();
                }
            ));
        }
        BottomSheetHelper.showActionSheet(
            this,
            "Sleep Timer",
            "Volume akan mengecil otomatis dalam 5 detik terakhir",
            null,
            items
        );
    }

    private void showAuthSheet() {
        SupabaseMusicRepo repo = SupabaseMusicRepo.get(getApplicationContext());
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(2), dp(4), dp(2), dp(4));

        final Dialog[] dlgRef = new Dialog[1];

        if (repo.isLoggedIn()) {
            // Logged-in Profile Card
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackground(box(BG_CARD, ACCENT, 10));
            card.setPadding(dp(14), dp(14), dp(14), dp(14));

            String display = repo.getActiveDisplayName();
            String uname = repo.getActiveUsername();
            String initial = display.isEmpty() ? "U" : display.substring(0, 1).toUpperCase();

            TextView avatar = new TextView(this);
            avatar.setText(initial);
            avatar.setTextColor(Color.BLACK);
            avatar.setTextSize(18);
            avatar.setTypeface(Typeface.DEFAULT_BOLD);
            avatar.setGravity(Gravity.CENTER);
            avatar.setBackground(box(ACCENT, 0, 22));
            LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(44), dp(44));
            avLp.rightMargin = dp(12);
            card.addView(avatar, avLp);

            LinearLayout infoCol = new LinearLayout(this);
            infoCol.setOrientation(LinearLayout.VERTICAL);
            TextView nameTv = new TextView(this);
            nameTv.setText(display);
            nameTv.setTextColor(FG_PRIMARY);
            nameTv.setTextSize(16);
            nameTv.setTypeface(Typeface.DEFAULT_BOLD);
            TextView userTv = new TextView(this);
            userTv.setText("@" + uname + " · Sesi aktif di cache");
            userTv.setTextColor(ACCENT);
            userTv.setTextSize(12);
            infoCol.addView(nameTv);
            infoCol.addView(userTv);
            card.addView(infoCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            body.addView(card);

            TextView note = new TextView(this);
            note.setText("Playlist, lagu yang disukai, riwayat putar, dan algoritma rekomendasi terisolasi khusus untuk akun ini di Supabase (schema: music).");
            note.setTextColor(FG_SECONDARY);
            note.setTextSize(12);
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nlp.topMargin = dp(12);
            nlp.bottomMargin = dp(16);
            body.addView(note, nlp);

            Button logoutBtn = BottomSheetHelper.styleSecondaryButton(this, "Keluar dari Akun");
            logoutBtn.setTextColor(Color.parseColor("#EF4444"));
            logoutBtn.setOnClickListener(v -> {
                repo.logout();
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                updateAccountButtonUi();
                Toast.makeText(this, "Berhasil keluar. Beralih ke mode tamu.", Toast.LENGTH_SHORT).show();
                io.execute(() -> {
                    StandaloneClient.syncTasteProfile(getApplicationContext(), true);
                    uiSafe(() -> {
                        if ("library".equals(currentTab)) openLibraryMode("playlists");
                        else if ("home".equals(currentTab)) loadDiscoverAsync();
                    });
                });
            });
            body.addView(logoutBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));

            dlgRef[0] = BottomSheetHelper.showCustomSheet(this, "Akun LokalFM", "Sinkronisasi pribadi & cache sesi aktif", body);
            return;
        }

        // Guest: Login / Register segmented switch
        final boolean[] isRegister = new boolean[]{false};

        LinearLayout segWrap = new LinearLayout(this);
        segWrap.setOrientation(LinearLayout.HORIZONTAL);
        segWrap.setBackground(box(BG_CARD, BORDER_SUBTLE, 8));
        segWrap.setPadding(dp(4), dp(4), dp(4), dp(4));
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        swLp.bottomMargin = dp(14);
        segWrap.setLayoutParams(swLp);

        Button tabLogin = new Button(this);
        tabLogin.setText("Masuk");
        tabLogin.setAllCaps(false);
        tabLogin.setTextSize(13);
        Button tabReg = new Button(this);
        tabReg.setText("Daftar Baru");
        tabReg.setAllCaps(false);
        tabReg.setTextSize(13);
        segWrap.addView(tabLogin, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        segWrap.addView(tabReg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        body.addView(segWrap);

        EditText userInput = BottomSheetHelper.styleInput(this, "Username (huruf, angka, _)", "");
        LinearLayout.LayoutParams inpLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        inpLp.bottomMargin = dp(10);
        body.addView(userInput, inpLp);

        EditText displayInput = BottomSheetHelper.styleInput(this, "Nama Tampilan (opsional)", "");
        LinearLayout.LayoutParams dispLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        dispLp.bottomMargin = dp(10);
        displayInput.setVisibility(View.GONE);
        body.addView(displayInput, dispLp);

        EditText passInput = BottomSheetHelper.styleInput(this, "Password (min. 4 karakter)", "");
        passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        pLp.bottomMargin = dp(8);
        body.addView(passInput, pLp);

        TextView errTv = new TextView(this);
        errTv.setTextColor(Color.parseColor("#EF4444"));
        errTv.setTextSize(12);
        errTv.setVisibility(View.GONE);
        LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        eLp.bottomMargin = dp(10);
        body.addView(errTv, eLp);

        Button submitBtn = BottomSheetHelper.stylePrimaryButton(this, "Masuk ke Akun");
        body.addView(submitBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)));

        Runnable refreshTabs = () -> {
            if (isRegister[0]) {
                tabReg.setBackground(box(ACCENT, 0, 6));
                tabReg.setTextColor(Color.BLACK);
                tabReg.setTypeface(Typeface.DEFAULT_BOLD);
                tabLogin.setBackground(null);
                tabLogin.setTextColor(FG_SECONDARY);
                tabLogin.setTypeface(Typeface.DEFAULT);
                displayInput.setVisibility(View.VISIBLE);
                submitBtn.setText("Buat Akun & Masuk");
            } else {
                tabLogin.setBackground(box(ACCENT, 0, 6));
                tabLogin.setTextColor(Color.BLACK);
                tabLogin.setTypeface(Typeface.DEFAULT_BOLD);
                tabReg.setBackground(null);
                tabReg.setTextColor(FG_SECONDARY);
                tabReg.setTypeface(Typeface.DEFAULT);
                displayInput.setVisibility(View.GONE);
                submitBtn.setText("Masuk ke Akun");
            }
            errTv.setVisibility(View.GONE);
        };
        refreshTabs.run();

        tabLogin.setOnClickListener(v -> { isRegister[0] = false; refreshTabs.run(); });
        tabReg.setOnClickListener(v -> { isRegister[0] = true; refreshTabs.run(); });

        submitBtn.setOnClickListener(v -> {
            String u = userInput.getText().toString().trim();
            String p = passInput.getText().toString();
            String dn = displayInput.getText().toString().trim();
            if (u.length() < 3) {
                errTv.setText("Username minimal 3 karakter");
                errTv.setVisibility(View.VISIBLE);
                return;
            }
            if (p.length() < 4) {
                errTv.setText("Password minimal 4 karakter");
                errTv.setVisibility(View.VISIBLE);
                return;
            }
            errTv.setVisibility(View.GONE);
            submitBtn.setEnabled(false);
            submitBtn.setText(isRegister[0] ? "Mendaftarkan..." : "Memverifikasi...");
            io.execute(() -> {
                SupabaseMusicRepo.AuthResult res = isRegister[0]
                    ? repo.registerUser(u, p, dn)
                    : repo.loginUser(u, p);
                if (res.ok) {
                    StandaloneClient.syncTasteProfile(getApplicationContext(), true);
                }
                uiSafe(() -> {
                    submitBtn.setEnabled(true);
                    if (!res.ok) {
                        submitBtn.setText(isRegister[0] ? "Buat Akun & Masuk" : "Masuk ke Akun");
                        errTv.setText(res.error);
                        errTv.setVisibility(View.VISIBLE);
                        return;
                    }
                    if (dlgRef[0] != null) dlgRef[0].dismiss();
                    updateAccountButtonUi();
                    Toast.makeText(this, "Selamat datang, " + res.displayName, Toast.LENGTH_SHORT).show();
                    if ("library".equals(currentTab)) openLibraryMode("playlists");
                    else if ("home".equals(currentTab)) loadDiscoverAsync();
                });
            });
        });

        dlgRef[0] = BottomSheetHelper.showCustomSheet(
            this,
            "Masuk atau Daftar",
            "Pisahkan playlist, lagu disukai, dan selera musik per akun",
            body
        );
    }

    private void showSettingsDialog() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(2), dp(4), dp(2), dp(4));

        TextView lblDb = new TextView(this);
        lblDb.setText("Supabase PostgreSQL URL (schema: music)");
        lblDb.setTextColor(FG_SECONDARY);
        lblDb.setTextSize(12);
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        l1.bottomMargin = dp(6);
        body.addView(lblDb, l1);

        EditText dbInput = BottomSheetHelper.styleInput(this, "postgresql://...", supabaseDbUrl);
        LinearLayout.LayoutParams d1 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        d1.bottomMargin = dp(14);
        body.addView(dbInput, d1);

        TextView lblPc = new TextView(this);
        lblPc.setText("Server PC Windows (opsional)");
        lblPc.setTextColor(FG_SECONDARY);
        lblPc.setTextSize(12);
        LinearLayout.LayoutParams l2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        l2.bottomMargin = dp(6);
        body.addView(lblPc, l2);

        EditText pcInput = BottomSheetHelper.styleInput(this, "http://192.168.1.7:3456", pcServerUrl);
        LinearLayout.LayoutParams d2 = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        d2.bottomMargin = dp(16);
        body.addView(pcInput, d2);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        final Dialog[] dlgRef = new Dialog[1];

        Button autoBtn = BottomSheetHelper.styleSecondaryButton(this, "Auto PC + HP");
        autoBtn.setOnClickListener(v -> {
            String dbU = dbInput.getText().toString().trim();
            if (!dbU.isEmpty()) {
                supabaseDbUrl = dbU;
                SupabaseMusicRepo.get(getApplicationContext()).reconfigure(supabaseDbUrl);
            }
            String u = pcInput.getText().toString().trim();
            if (!u.isEmpty()) pcServerUrl = u;
            standaloneOnly = false;
            prefs.edit().putBoolean("standalone_only", false).putString("server_url", pcServerUrl).putString("database_url", supabaseDbUrl).apply();
            RustBridge.initServer(pcServerUrl);
            uiHandler.removeCallbacks(pcWindowsPoller);
            uiHandler.postDelayed(pcWindowsPoller, 2000);
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            loadDiscoverAsync();
        });
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        b1.rightMargin = dp(8);
        btns.addView(autoBtn, b1);

        Button soloBtn = BottomSheetHelper.stylePrimaryButton(this, "Mode Mandiri");
        soloBtn.setOnClickListener(v -> {
            String dbU = dbInput.getText().toString().trim();
            if (!dbU.isEmpty()) {
                supabaseDbUrl = dbU;
                SupabaseMusicRepo.get(getApplicationContext()).reconfigure(supabaseDbUrl);
            }
            standaloneOnly = true;
            uiHandler.removeCallbacks(pcWindowsPoller);
            prefs.edit().putBoolean("standalone_only", true).putString("database_url", supabaseDbUrl).apply();
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            loadDiscoverAsync();
        });
        btns.addView(soloBtn, new LinearLayout.LayoutParams(0, dp(44), 1f));
        body.addView(btns);

        View divider = new View(this);
        divider.setBackgroundColor(BORDER_SUBTLE);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        divLp.topMargin = dp(16);
        divLp.bottomMargin = dp(12);
        body.addView(divider, divLp);

        String verLabel = getInstalledVersionName();
        TextView lblVer = new TextView(this);
        lblVer.setText("Pembaruan Aplikasi (terpasang v" + verLabel + ")");
        lblVer.setTextColor(FG_SECONDARY);
        lblVer.setTextSize(12);
        LinearLayout.LayoutParams lvLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lvLp.bottomMargin = dp(8);
        body.addView(lblVer, lvLp);

        Button updateBtn = BottomSheetHelper.styleSecondaryButton(this, "Cek Update (GitHub)");
        updateBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            checkGithubUpdate();
        });
        body.addView(updateBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));

        dlgRef[0] = BottomSheetHelper.showCustomSheet(
            this,
            "Pengaturan Supabase & Mode",
            "Mode Mandiri memakai YouTube Music dan Supabase langsung tanpa server PC",
            body
        );
    }

    private String getInstalledVersionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null && pi.versionName != null && !pi.versionName.trim().isEmpty()) {
                return pi.versionName.trim();
            }
        } catch (Throwable ignored) {}
        return "1.0.0";
    }

    private static int compareVersionNames(String remote, String current) {
        String r = remote == null ? "" : remote.trim().replaceFirst("^[vV]", "");
        String c = current == null ? "" : current.trim().replaceFirst("^[vV]", "");
        String[] rp = r.split("\\.");
        String[] cp = c.split("\\.");
        int len = Math.max(rp.length, cp.length);
        for (int i = 0; i < len; i++) {
            int rv = 0;
            int cv = 0;
            try { if (i < rp.length) rv = Integer.parseInt(rp[i].replaceAll("[^0-9].*$", "")); } catch (Throwable ignored) {}
            try { if (i < cp.length) cv = Integer.parseInt(cp[i].replaceAll("[^0-9].*$", "")); } catch (Throwable ignored) {}
            if (rv != cv) return Integer.compare(rv, cv);
        }
        return 0;
    }

    private void checkGithubUpdate() {
        final String currentVer = getInstalledVersionName();
        final String fallbackUrl = "https://github.com/GrowthToBetter/music/releases/latest";
        Toast.makeText(this, "Memeriksa rilis terbaru di GitHub...", Toast.LENGTH_SHORT).show();
        io.execute(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL("https://api.github.com/repos/GrowthToBetter/music/releases/latest");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "LokalFM-Android/" + currentVer);

                int code = conn.getResponseCode();
                if (code == 404) {
                    runOnUiThread(() -> showUpdateResultSheet(
                        "Belum Ada Rilis Publik",
                        "Versi terpasang: v" + currentVer,
                        "Belum ada rilis APK yang dipublikasikan di GitHub Releases. Buka halaman repositori untuk cek manual.",
                        "Buka GitHub Releases",
                        fallbackUrl
                    ));
                    return;
                }
                if (code < 200 || code >= 300) {
                    throw new RuntimeException("HTTP " + code);
                }

                StringBuilder sb = new StringBuilder();
                try (InputStream is = conn.getInputStream();
                     BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line).append('\n');
                }
                JSONObject rel = new JSONObject(sb.toString());
                String tag = rel.optString("tag_name", "").trim();
                String htmlUrl = rel.optString("html_url", fallbackUrl).trim();
                String bodyText = rel.optString("body", "").trim();
                String apkUrl = htmlUrl;
                String apkInfo = "";

                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a == null) continue;
                        String name = a.optString("name", "");
                        if (name.toLowerCase().endsWith(".apk")) {
                            String dl = a.optString("browser_download_url", "");
                            if (!dl.isEmpty()) apkUrl = dl;
                            long bytes = a.optLong("size", 0);
                            String sizeStr = bytes >= 1024 * 1024
                                ? String.format(java.util.Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
                                : (bytes > 0 ? (bytes / 1024) + " KB" : "");
                            apkInfo = sizeStr.isEmpty() ? name : (name + " (" + sizeStr + ")");
                            break;
                        }
                    }
                }

                boolean hasUpdate = !tag.isEmpty() && compareVersionNames(tag, currentVer) > 0;
                String finalTag = tag.isEmpty() ? ("v" + currentVer) : tag;
                String finalUrl = apkUrl;
                StringBuilder details = new StringBuilder();
                if (!apkInfo.isEmpty()) details.append("Berkas: ").append(apkInfo).append("\n\n");
                if (!bodyText.isEmpty()) {
                    details.append(bodyText.length() > 600 ? bodyText.substring(0, 600) + "..." : bodyText);
                } else {
                    details.append(hasUpdate
                        ? "Versi baru tersedia di GitHub Releases. Unduh APK lalu pasang menimpa versi saat ini."
                        : "Aplikasi yang terpasang sudah menggunakan versi terbaru.");
                }
                String msgText = details.toString();

                runOnUiThread(() -> showUpdateResultSheet(
                    hasUpdate ? ("Update Tersedia: " + finalTag) : "Versi Sudah Terbaru",
                    "Terpasang v" + currentVer + " / Rilis " + finalTag,
                    msgText,
                    hasUpdate ? ("Unduh " + finalTag) : "Buka GitHub Releases",
                    hasUpdate ? finalUrl : htmlUrl
                ));
            } catch (Throwable err) {
                String errMsg = err.getMessage() != null ? err.getMessage() : "Koneksi gagal";
                runOnUiThread(() -> showUpdateResultSheet(
                    "Gagal Memeriksa Update",
                    "Versi terpasang: v" + currentVer,
                    "Tidak dapat terhubung ke GitHub Releases (" + errMsg + "). Periksa koneksi internet lalu coba lagi.",
                    "Buka Halaman Unduh",
                    "https://growthtobetter.github.io/music/"
                ));
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private void showUpdateResultSheet(String title, String subtitle, String message, String ctaLabel, String targetUrl) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(2), dp(4), dp(2), dp(4));

        TextView tv = new TextView(this);
        tv.setText(message);
        tv.setTextColor(FG_PRIMARY);
        tv.setTextSize(13);
        tv.setLineSpacing(dp(3), 1f);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tLp.bottomMargin = dp(16);
        body.addView(tv, tLp);

        final Dialog[] dlgRef = new Dialog[1];
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);

        Button closeBtn = BottomSheetHelper.styleSecondaryButton(this, "Tutup");
        closeBtn.setOnClickListener(v -> { if (dlgRef[0] != null) dlgRef[0].dismiss(); });
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        cLp.rightMargin = dp(8);
        row.addView(closeBtn, cLp);

        Button openBtn = BottomSheetHelper.stylePrimaryButton(this, ctaLabel);
        openBtn.setOnClickListener(v -> {
            if (dlgRef[0] != null) dlgRef[0].dismiss();
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)));
            } catch (Throwable ignored) {
                Toast.makeText(this, "Gagal membuka tautan di peramban", Toast.LENGTH_SHORT).show();
            }
        });
        row.addView(openBtn, new LinearLayout.LayoutParams(0, dp(44), 1.3f));
        body.addView(row);

        dlgRef[0] = BottomSheetHelper.showCustomSheet(this, title, subtitle, body);
    }

    private void setSubtitle(String msg) {
        subtitleStatus.setText(msg != null ? msg : "");
    }

    private static String fmtMs(int ms) {
        int s = Math.max(0, ms / 1000);
        int m = s / 60;
        int r = s % 60;
        return m + ":" + (r < 10 ? "0" : "") + r;
    }

    private static final class TrackRow {
        final String id, title, artist, thumbUrl, trendLabel, matchReason;
        final int year, durationSec;
        boolean isLiked;
        TrackRow(String id, String title, String artist, String thumbUrl, int year, String trendLabel, String matchReason, int durationSec, boolean isLiked) {
            this.id = id; this.title = title; this.artist = artist; this.thumbUrl = thumbUrl;
            this.year = year; this.trendLabel = trendLabel; this.matchReason = matchReason;
            this.durationSec = durationSec; this.isLiked = isLiked;
        }
    }

    private static final class PlaylistRow {
        final String id, name, description, coverUrl;
        final int trackCount;
        final boolean isLikedShortcut;
        final boolean isSystem;
        PlaylistRow(String id, String name, String desc, String coverUrl, int count, boolean liked, boolean isSystem) {
            this.id = id; this.name = name; this.description = desc;
            this.coverUrl = coverUrl; this.trackCount = count;
            this.isLikedShortcut = liked; this.isSystem = isSystem;
        }
    }

    private static final class QueueRow {
        final int queueIndex;
        final String title, artist, thumbUrl, badge;
        final boolean isCurrent;
        QueueRow(int idx, String title, String artist, String thumbUrl, String badge, boolean cur) {
            this.queueIndex = idx; this.title = title; this.artist = artist;
            this.thumbUrl = thumbUrl; this.badge = badge; this.isCurrent = cur;
        }
    }

    private static final class TrackHolder {
        FrameLayout root;
        LinearLayout swipeBg, fgCard;
        ImageView swipeIcon, art, likeIcon, moreIcon;
        TextView swipeLabel, title, sub;
        EqualizerView eq;
        FrameLayout likeWrap, moreWrap;
    }

    private static final class PlaylistHolder {
        FrameLayout artWrap, moreWrap;
        ImageView art, fallbackIcon, moreIcon;
        TextView title, sub;
    }

    private static final class QueueHolder {
        FrameLayout root, dragWrap;
        LinearLayout swipeBg, fgCard;
        ImageView swipeIcon, art, dragIcon;
        TextView swipeLabel, title, sub;
        EqualizerView eq;
    }

    private class PlaylistListAdapter extends BaseAdapter {
        private final int sidePadDp;
        PlaylistListAdapter(int sidePadDp) { this.sidePadDp = sidePadDp; }
        @Override public int getCount() { return libraryPlaylists.size(); }
        @Override public Object getItem(int p) { return libraryPlaylists.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            PlaylistHolder h;
            LinearLayout row;
            if (convert instanceof LinearLayout && convert.getTag() instanceof PlaylistHolder) {
                row = (LinearLayout) convert;
                h = (PlaylistHolder) convert.getTag();
            } else {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(sidePadDp), dp(10), dp(sidePadDp), dp(10));
                row.setMinimumHeight(dp(78));

                FrameLayout artWrap = new FrameLayout(MainActivity.this);
                LinearLayout.LayoutParams awLp = new LinearLayout.LayoutParams(dp(58), dp(58));
                awLp.rightMargin = dp(14);
                artWrap.setLayoutParams(awLp);
                ArtworkLoader.applyRoundedOutline(artWrap, dp(6));

                ImageView art = new ImageView(MainActivity.this);
                art.setScaleType(ImageView.ScaleType.CENTER_CROP);
                art.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                ImageView fallbackIcon = new ImageView(MainActivity.this);
                fallbackIcon.setLayoutParams(new FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER));

                artWrap.addView(art);
                artWrap.addView(fallbackIcon);

                LinearLayout meta = new LinearLayout(MainActivity.this);
                meta.setOrientation(LinearLayout.VERTICAL);
                meta.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView t1 = new TextView(MainActivity.this);
                t1.setTextColor(FG_PRIMARY);
                t1.setTextSize(16);
                t1.setTypeface(Typeface.DEFAULT_BOLD);
                t1.setSingleLine(true);
                t1.setEllipsize(TextUtils.TruncateAt.END);

                TextView t2 = new TextView(MainActivity.this);
                t2.setTextColor(FG_SECONDARY);
                t2.setTextSize(13);
                t2.setSingleLine(true);
                t2.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams t2Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                t2Lp.topMargin = dp(3);
                t2.setLayoutParams(t2Lp);

                meta.addView(t1);
                meta.addView(t2);

                FrameLayout moreWrap = new FrameLayout(MainActivity.this);
                moreWrap.setFocusable(false);
                moreWrap.setFocusableInTouchMode(false);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(dp(40), dp(44));
                cLp.leftMargin = dp(4);
                moreWrap.setLayoutParams(cLp);
                ImageView moreIc = new ImageView(MainActivity.this);
                moreIc.setLayoutParams(new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
                moreWrap.addView(moreIc);

                row.addView(artWrap);
                row.addView(meta);
                row.addView(moreWrap);

                h = new PlaylistHolder();
                h.artWrap = artWrap;
                h.art = art;
                h.fallbackIcon = fallbackIcon;
                h.title = t1;
                h.sub = t2;
                h.moreWrap = moreWrap;
                h.moreIcon = moreIc;
                row.setTag(h);
            }

            PlaylistRow pr = libraryPlaylists.get(pos);
            h.title.setText(pr.name);
            String descPart = (pr.description != null && !pr.description.isEmpty()) ? (" · " + pr.description) : "";
            h.sub.setText((pr.isLikedShortcut ? "Disematkan · " : "Playlist · ") + pr.trackCount + " lagu" + descPart);

            boolean showMoreMenu = !pr.isLikedShortcut && (!pr.isSystem || "offline".equals(currentLibMode));
            if (showMoreMenu) {
                h.moreIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.MORE_VERT, FG_SECONDARY, dp(18)));
                h.moreWrap.setContentDescription("Opsi playlist " + pr.name);
                h.moreWrap.setOnClickListener(v -> showPlaylistOptionsSheet(pr));
            } else {
                h.moreIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.CHEVRON_RIGHT, FG_MUTED, dp(18)));
                h.moreWrap.setContentDescription(null);
                h.moreWrap.setOnClickListener(null);
                h.moreWrap.setClickable(false);
            }

            row.setOnClickListener(v -> {
                if (pr.isLikedShortcut) openLibraryMode("liked");
                else {
                    activePlaylistId = pr.id;
                    activePlaylistName = pr.name;
                    activePlaylistCover = pr.coverUrl;
                    activePlaylistIsSystem = pr.isSystem;
                    activePlaylistOfflineOnly = "offline".equals(currentLibMode);
                    openLibraryMode("playlist_detail");
                }
            });
            row.setOnLongClickListener(v -> {
                if (showMoreMenu) {
                    showPlaylistOptionsSheet(pr);
                    return true;
                }
                return false;
            });

            if (pr.isLikedShortcut) {
                h.art.setVisibility(View.GONE);
                h.fallbackIcon.setVisibility(View.VISIBLE);
                h.fallbackIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.HEART_FILLED, ACCENT, dp(24)));
                // Brand-aligned dark emerald matte tile (zero generic blue-purple gradient)
                h.artWrap.setBackground(box(BG_EMERALD_MUTED, ACCENT, 6));
            } else if (pr.coverUrl != null && !pr.coverUrl.isEmpty()) {
                h.fallbackIcon.setVisibility(View.GONE);
                h.art.setVisibility(View.VISIBLE);
                h.artWrap.setBackgroundColor(BG_CARD);
                ArtworkLoader.load(h.art, pr.coverUrl, dp(60));
            } else {
                h.art.setVisibility(View.GONE);
                h.fallbackIcon.setVisibility(View.VISIBLE);
                h.fallbackIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.MUSIC_NOTE, FG_SECONDARY, dp(24)));
                h.artWrap.setBackground(box(BG_CARD, BORDER_SUBTLE, 6));
            }
            return row;
        }
    }

    /**
     * Track row adapter with crisp vector icons, live EqualizerView, and bidirectional swipe gestures:
     * - Swipe Right -> Add to Queue (emerald reveal + QUEUE_ADD vector icon)
     * - Swipe Left  -> Remove from Playlist (in playlist_detail) / Remove from Liked (in liked) / Play Next (elsewhere)
     */
    private class TrackListAdapter extends BaseAdapter {
        private final int sidePadDp;
        TrackListAdapter(int sidePadDp) { this.sidePadDp = sidePadDp; }
        @Override public int getCount() { return visibleTracks.size(); }
        @Override public Object getItem(int p) { return visibleTracks.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            TrackHolder h;
            FrameLayout root;
            if (convert instanceof FrameLayout && convert.getTag() instanceof TrackHolder) {
                root = (FrameLayout) convert;
                h = (TrackHolder) convert.getTag();
            } else {
                root = new FrameLayout(MainActivity.this);
                root.setLayoutParams(new ListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                LinearLayout swipeBg = new LinearLayout(MainActivity.this);
                swipeBg.setOrientation(LinearLayout.HORIZONTAL);
                swipeBg.setGravity(Gravity.CENTER_VERTICAL);
                swipeBg.setPadding(dp(20), 0, dp(20), 0);
                swipeBg.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                ImageView swipeIcon = new ImageView(MainActivity.this);
                LinearLayout.LayoutParams swiLp = new LinearLayout.LayoutParams(dp(20), dp(20));
                swiLp.rightMargin = dp(8);
                swipeIcon.setLayoutParams(swiLp);

                TextView swipeLabel = new TextView(MainActivity.this);
                swipeLabel.setTextColor(FG_PRIMARY);
                swipeLabel.setTextSize(12);
                swipeLabel.setTypeface(Typeface.DEFAULT_BOLD);

                swipeBg.addView(swipeIcon);
                swipeBg.addView(swipeLabel);

                LinearLayout fg = new LinearLayout(MainActivity.this);
                fg.setOrientation(LinearLayout.HORIZONTAL);
                fg.setGravity(Gravity.CENTER_VERTICAL);
                fg.setBackgroundColor(BG_CANVAS);
                fg.setPadding(dp(sidePadDp), dp(9), dp(Math.max(8, sidePadDp - 6)), dp(9));
                fg.setMinimumHeight(dp(72));
                fg.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                ImageView art = new ImageView(MainActivity.this);
                art.setScaleType(ImageView.ScaleType.CENTER_CROP);
                LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(dp(54), dp(54));
                artLp.rightMargin = dp(14);
                art.setLayoutParams(artLp);
                ArtworkLoader.applyRoundedOutline(art, dp(6));
                art.setBackgroundColor(BG_CARD);

                LinearLayout meta = new LinearLayout(MainActivity.this);
                meta.setOrientation(LinearLayout.VERTICAL);
                meta.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                LinearLayout titleRow = new LinearLayout(MainActivity.this);
                titleRow.setOrientation(LinearLayout.HORIZONTAL);
                titleRow.setGravity(Gravity.CENTER_VERTICAL);

                EqualizerView eq = new EqualizerView(MainActivity.this);
                LinearLayout.LayoutParams eqLp = new LinearLayout.LayoutParams(dp(13), dp(13));
                eqLp.rightMargin = dp(6);
                eq.setLayoutParams(eqLp);
                eq.setVisibility(View.GONE);

                TextView t1 = new TextView(MainActivity.this);
                t1.setTextSize(15);
                t1.setTypeface(Typeface.DEFAULT_BOLD);
                t1.setSingleLine(true);
                t1.setEllipsize(TextUtils.TruncateAt.END);

                titleRow.addView(eq);
                titleRow.addView(t1);

                TextView t2 = new TextView(MainActivity.this);
                t2.setTextSize(13);
                t2.setTextColor(FG_SECONDARY);
                t2.setSingleLine(true);
                t2.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams t2Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                t2Lp.topMargin = dp(3);
                t2.setLayoutParams(t2Lp);

                meta.addView(titleRow);
                meta.addView(t2);

                FrameLayout likeWrap = new FrameLayout(MainActivity.this);
                likeWrap.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
                ImageView likeIcon = new ImageView(MainActivity.this);
                likeIcon.setLayoutParams(new FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER));
                likeWrap.addView(likeIcon);

                FrameLayout moreWrap = new FrameLayout(MainActivity.this);
                moreWrap.setLayoutParams(new LinearLayout.LayoutParams(dp(38), dp(44)));
                ImageView moreIcon = new ImageView(MainActivity.this);
                moreIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.MORE_VERT, FG_MUTED, dp(18)));
                moreIcon.setLayoutParams(new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
                moreWrap.addView(moreIcon);

                fg.addView(art);
                fg.addView(meta);
                fg.addView(likeWrap);
                fg.addView(moreWrap);

                root.addView(swipeBg);
                root.addView(fg);

                h = new TrackHolder();
                h.root = root;
                h.swipeBg = swipeBg;
                h.swipeIcon = swipeIcon;
                h.swipeLabel = swipeLabel;
                h.fgCard = fg;
                h.art = art;
                h.eq = eq;
                h.title = t1;
                h.sub = t2;
                h.likeWrap = likeWrap;
                h.likeIcon = likeIcon;
                h.moreWrap = moreWrap;
                h.moreIcon = moreIcon;
                root.setTag(h);
            }

            final TrackRow tr = visibleTracks.get(pos);
            final boolean isActive = tr.id.equals(activeTrackId);
            final boolean inPlaylistDetail = "library".equals(currentTab) && "playlist_detail".equals(currentLibMode);
            final boolean inLikedList = "library".equals(currentTab) && "liked".equals(currentLibMode);

            h.fgCard.setTranslationX(0f);
            h.swipeBg.setBackgroundColor(BG_CANVAS);
            h.swipeLabel.setText("");

            ArtworkLoader.load(h.art, tr.thumbUrl, dp(56));
            h.title.setText(tr.title);
            h.title.setTextColor(isActive ? ACCENT : FG_PRIMARY);
            h.eq.setVisibility(isActive ? View.VISIBLE : View.GONE);
            h.eq.setPlaying(isActive && activeTrackPlaying);

            StringBuilder sub = new StringBuilder(tr.artist);
            if (tr.matchReason != null && !tr.matchReason.isEmpty() && !"Trending".equals(tr.matchReason)) {
                sub.append(" · ").append(tr.matchReason);
            }
            if (tr.year > 0) sub.append(" · ").append(tr.year);
            if (!tr.trendLabel.isEmpty()) sub.append(" · ").append(tr.trendLabel);
            if (tr.durationSec > 0) sub.append(" · ").append(fmtMs(tr.durationSec * 1000));
            h.sub.setText(sub.toString());

            h.likeIcon.setImageDrawable(VectorIcons.make(
                tr.isLiked ? VectorIcons.Kind.HEART_FILLED : VectorIcons.Kind.HEART_OUTLINE,
                tr.isLiked ? ACCENT : FG_MUTED,
                dp(19)
            ));
            h.likeWrap.setOnClickListener(v -> toggleLikeTrack(tr, h.likeIcon));
            h.moreWrap.setOnClickListener(v -> showTrackActionsDialog(pos, tr));

            // Bidirectional Swipe Gesture on Track Row
            final float[] startXY = new float[2];
            final boolean[] swiping = new boolean[1];
            h.fgCard.setOnTouchListener((v, ev) -> {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startXY[0] = ev.getRawX();
                        startXY[1] = ev.getRawY();
                        swiping[0] = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = ev.getRawX() - startXY[0];
                        float dy = ev.getRawY() - startXY[1];
                        if (!swiping[0] && Math.abs(dx) > touchSlopPx && Math.abs(dx) > Math.abs(dy) * 1.25f) {
                            swiping[0] = true;
                            if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        }
                        if (swiping[0]) {
                            v.setTranslationX(dx);
                            if (dx > 0) {
                                h.swipeBg.setBackgroundColor(SWIPE_ADD_BG);
                                h.swipeBg.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                                h.swipeIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.QUEUE_ADD, FG_PRIMARY, dp(20)));
                                h.swipeLabel.setText("TAMBAH ANTREAN");
                            } else {
                                if (inPlaylistDetail || inLikedList) {
                                    h.swipeBg.setBackgroundColor(SWIPE_DEL_BG);
                                    h.swipeBg.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
                                    h.swipeIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.TRASH, FG_PRIMARY, dp(20)));
                                    h.swipeLabel.setText(inPlaylistDetail ? "HAPUS PLAYLIST" : "HAPUS DISUKAI");
                                } else {
                                    h.swipeBg.setBackgroundColor(SWIPE_NEXT_BG);
                                    h.swipeBg.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
                                    h.swipeIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.PLAY_NEXT, ACCENT, dp(20)));
                                    h.swipeLabel.setText("PLAY NEXT");
                                }
                            }
                            return true;
                        }
                        return false;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        boolean isUp = (ev.getActionMasked() == MotionEvent.ACTION_UP);
                        if (swiping[0]) {
                            float finalDx = ev.getRawX() - startXY[0];
                            float threshold = Math.max(dp(84), v.getWidth() * 0.24f);
                            if (isUp && finalDx > threshold) {
                                // Swipe Right -> Add to Queue & spring back
                                io.execute(() -> { RustBridge.addLastTrackToQueue(pos, false); notifyQueueChanged(); });
                                Toast.makeText(MainActivity.this, "Ditambahkan ke antrean", Toast.LENGTH_SHORT).show();
                                v.animate().translationX(0f).setDuration(180).start();
                            } else if (isUp && finalDx < -threshold) {
                                if (inPlaylistDetail) {
                                    v.animate().translationX(-v.getWidth()).setDuration(170).withEndAction(() -> {
                                        removeTrackFromCurrentPlaylist(pos, tr);
                                    }).start();
                                } else if (inLikedList) {
                                    v.animate().translationX(-v.getWidth()).setDuration(170).withEndAction(() -> {
                                        toggleLikeTrack(tr, null);
                                    }).start();
                                } else {
                                    io.execute(() -> { RustBridge.addLastTrackToQueue(pos, true); notifyQueueChanged(); });
                                    Toast.makeText(MainActivity.this, "Akan diputar berikutnya (Play Next)", Toast.LENGTH_SHORT).show();
                                    v.animate().translationX(0f).setDuration(180).start();
                                }
                            } else {
                                v.animate().translationX(0f).setDuration(170).start();
                            }
                            swiping[0] = false;
                            return true;
                        } else if (isUp) {
                            sendServiceAction(MusicPlaybackService.ACTION_PLAY_INDEX, "index", pos, true);
                            return true;
                        }
                        return false;
                }
                return false;
            });

            return root;
        }
    }

    /**
     * Queue adapter with vector swipe icons, live EqualizerView, and vertical drag grip handle.
     */
    private class QueueListAdapter extends BaseAdapter {
        private final int sidePadDp;
        QueueListAdapter(int sidePadDp) { this.sidePadDp = sidePadDp; }
        @Override public int getCount() { return queueRows.size(); }
        @Override public Object getItem(int p) { return queueRows.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            QueueHolder h;
            FrameLayout root;
            if (convert instanceof FrameLayout && convert.getTag() instanceof QueueHolder) {
                root = (FrameLayout) convert;
                h = (QueueHolder) convert.getTag();
            } else {
                root = new FrameLayout(MainActivity.this);
                root.setLayoutParams(new ListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                LinearLayout swipeBg = new LinearLayout(MainActivity.this);
                swipeBg.setOrientation(LinearLayout.HORIZONTAL);
                swipeBg.setGravity(Gravity.CENTER_VERTICAL);
                swipeBg.setPadding(dp(20), 0, dp(20), 0);
                swipeBg.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                ImageView swipeIcon = new ImageView(MainActivity.this);
                LinearLayout.LayoutParams swiLp = new LinearLayout.LayoutParams(dp(20), dp(20));
                swiLp.rightMargin = dp(8);
                swipeIcon.setLayoutParams(swiLp);

                TextView swipeLabel = new TextView(MainActivity.this);
                swipeLabel.setTextColor(FG_PRIMARY);
                swipeLabel.setTextSize(12);
                swipeLabel.setTypeface(Typeface.DEFAULT_BOLD);

                swipeBg.addView(swipeIcon);
                swipeBg.addView(swipeLabel);

                LinearLayout fg = new LinearLayout(MainActivity.this);
                fg.setOrientation(LinearLayout.HORIZONTAL);
                fg.setGravity(Gravity.CENTER_VERTICAL);
                fg.setBackgroundColor(BG_CANVAS);
                fg.setPadding(dp(sidePadDp), dp(9), dp(sidePadDp), dp(9));
                fg.setMinimumHeight(dp(72));
                fg.setLayoutParams(new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                ImageView art = new ImageView(MainActivity.this);
                art.setScaleType(ImageView.ScaleType.CENTER_CROP);
                LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(dp(50), dp(50));
                artLp.rightMargin = dp(12);
                art.setLayoutParams(artLp);
                ArtworkLoader.applyRoundedOutline(art, dp(6));
                art.setBackgroundColor(BG_CARD);

                LinearLayout meta = new LinearLayout(MainActivity.this);
                meta.setOrientation(LinearLayout.VERTICAL);
                meta.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                LinearLayout titleRow = new LinearLayout(MainActivity.this);
                titleRow.setOrientation(LinearLayout.HORIZONTAL);
                titleRow.setGravity(Gravity.CENTER_VERTICAL);

                EqualizerView eq = new EqualizerView(MainActivity.this);
                LinearLayout.LayoutParams eqLp = new LinearLayout.LayoutParams(dp(13), dp(13));
                eqLp.rightMargin = dp(6);
                eq.setLayoutParams(eqLp);
                eq.setVisibility(View.GONE);

                TextView t1 = new TextView(MainActivity.this);
                t1.setTextSize(15);
                t1.setTypeface(Typeface.DEFAULT_BOLD);
                t1.setSingleLine(true);
                t1.setEllipsize(TextUtils.TruncateAt.END);
                titleRow.addView(eq);
                titleRow.addView(t1);

                TextView t2 = new TextView(MainActivity.this);
                t2.setTextSize(12);
                t2.setTextColor(FG_SECONDARY);
                t2.setSingleLine(true);
                t2.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams t2Lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                t2Lp.topMargin = dp(3);
                t2.setLayoutParams(t2Lp);

                meta.addView(titleRow);
                meta.addView(t2);

                FrameLayout dragWrap = new FrameLayout(MainActivity.this);
                dragWrap.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(48)));
                dragWrap.setContentDescription("Seret untuk urutkan");
                ImageView dragIcon = new ImageView(MainActivity.this);
                dragIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.DRAG_HANDLE, FG_MUTED, dp(20)));
                dragIcon.setLayoutParams(new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
                dragWrap.addView(dragIcon);

                fg.addView(art);
                fg.addView(meta);
                fg.addView(dragWrap);

                root.addView(swipeBg);
                root.addView(fg);

                h = new QueueHolder();
                h.root = root;
                h.swipeBg = swipeBg;
                h.swipeIcon = swipeIcon;
                h.swipeLabel = swipeLabel;
                h.fgCard = fg;
                h.art = art;
                h.eq = eq;
                h.title = t1;
                h.sub = t2;
                h.dragWrap = dragWrap;
                h.dragIcon = dragIcon;
                root.setTag(h);
            }

            final QueueRow qr = queueRows.get(pos);
            h.fgCard.setTranslationX(0f);
            h.fgCard.setTranslationY(0f);
            h.fgCard.setScaleX(1f);
            h.fgCard.setScaleY(1f);
            h.fgCard.setBackgroundColor(qr.isCurrent ? BG_SURFACE : BG_CANVAS);
            h.swipeBg.setBackgroundColor(BG_CANVAS);
            h.swipeLabel.setText("");

            ArtworkLoader.load(h.art, qr.thumbUrl, dp(52));
            h.title.setText(qr.title);
            h.title.setTextColor(qr.isCurrent ? ACCENT : FG_PRIMARY);
            h.eq.setVisibility(qr.isCurrent ? View.VISIBLE : View.GONE);
            h.eq.setPlaying(qr.isCurrent && activeTrackPlaying);
            h.sub.setText(qr.badge.isEmpty() ? qr.artist : (qr.badge + " · " + qr.artist));
            h.dragWrap.setVisibility(qr.isCurrent ? View.INVISIBLE : View.VISIBLE);

            if (qr.isCurrent || qr.queueIndex < 0) {
                h.fgCard.setOnTouchListener(null);
                h.dragWrap.setOnTouchListener(null);
                return root;
            }

            final float[] startXY = new float[2];
            final boolean[] swiping = new boolean[1];
            h.fgCard.setOnTouchListener((v, ev) -> {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startXY[0] = ev.getRawX();
                        startXY[1] = ev.getRawY();
                        swiping[0] = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = ev.getRawX() - startXY[0];
                        float dy = ev.getRawY() - startXY[1];
                        if (!swiping[0] && Math.abs(dx) > touchSlopPx && Math.abs(dx) > Math.abs(dy) * 1.25f) {
                            swiping[0] = true;
                            if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        }
                        if (swiping[0]) {
                            v.setTranslationX(dx);
                            if (dx < 0) {
                                h.swipeBg.setBackgroundColor(SWIPE_DEL_BG);
                                h.swipeBg.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
                                h.swipeIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.TRASH, FG_PRIMARY, dp(20)));
                                h.swipeLabel.setText("HAPUS");
                            } else {
                                h.swipeBg.setBackgroundColor(SWIPE_ADD_BG);
                                h.swipeBg.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                                h.swipeIcon.setImageDrawable(VectorIcons.make(VectorIcons.Kind.PLAY_NEXT, FG_PRIMARY, dp(20)));
                                h.swipeLabel.setText("PLAY NEXT");
                            }
                            return true;
                        }
                        return false;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        boolean isUp = (ev.getActionMasked() == MotionEvent.ACTION_UP);
                        if (swiping[0]) {
                            float finalDx = ev.getRawX() - startXY[0];
                            float threshold = Math.max(dp(84), v.getWidth() * 0.25f);
                            if (isUp && finalDx < -threshold) {
                                v.animate().translationX(-v.getWidth()).setDuration(170).withEndAction(() -> {
                                    io.execute(() -> {
                                        RustBridge.removeQueueItem(qr.queueIndex);
                                        notifyQueueChanged();
                                        String delMsg = "smart_ai".equals(shuffleMode)
                                            ? "Dihapus · +1 lagu AI baru ditambahkan"
                                            : "Dihapus dari antrean";
                                        uiSafe(() -> Toast.makeText(MainActivity.this, delMsg, Toast.LENGTH_SHORT).show());
                                        refreshQueueAsync();
                                    });
                                }).start();
                            } else if (isUp && finalDx > threshold) {
                                v.animate().translationX(v.getWidth()).setDuration(170).withEndAction(() -> {
                                    io.execute(() -> {
                                        RustBridge.promoteQueueItem(qr.queueIndex);
                                        notifyQueueChanged();
                                        uiSafe(() -> Toast.makeText(MainActivity.this, "Dipindah ke Play Next", Toast.LENGTH_SHORT).show());
                                        refreshQueueAsync();
                                    });
                                }).start();
                            } else {
                                v.animate().translationX(0f).setDuration(170).start();
                            }
                            swiping[0] = false;
                            return true;
                        } else if (isUp) {
                            sendServiceAction(MusicPlaybackService.ACTION_JUMP_QUEUE, "index", qr.queueIndex, true);
                            return true;
                        }
                        return false;
                }
                return false;
            });

            final float[] dragStartY = new float[1];
            final int[] currentIdxBox = new int[]{qr.queueIndex};
            h.dragWrap.setOnTouchListener((v, ev) -> {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        dragStartY[0] = ev.getRawY();
                        currentIdxBox[0] = qr.queueIndex;
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        h.fgCard.setBackgroundColor(BG_MINI);
                        h.fgCard.animate().scaleX(1.02f).scaleY(1.03f).setDuration(100).start();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dy = ev.getRawY() - dragStartY[0];
                        h.fgCard.setTranslationY(dy * 0.5f);
                        int stepPx = dp(60);
                        if (dy < -stepPx && currentIdxBox[0] > 1) {
                            int from = currentIdxBox[0];
                            int to = from - 1;
                            currentIdxBox[0] = to;
                            dragStartY[0] = ev.getRawY();
                            h.fgCard.setTranslationY(0f);
                            io.execute(() -> { RustBridge.moveQueueItem(from, to); notifyQueueChanged(); refreshQueueAsync(); });
                        } else if (dy > stepPx) {
                            int from = currentIdxBox[0];
                            int to = from + 1;
                            currentIdxBox[0] = to;
                            dragStartY[0] = ev.getRawY();
                            h.fgCard.setTranslationY(0f);
                            io.execute(() -> { RustBridge.moveQueueItem(from, to); notifyQueueChanged(); refreshQueueAsync(); });
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        h.fgCard.setBackgroundColor(BG_CANVAS);
                        h.fgCard.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(140).start();
                        return true;
                }
                return false;
            });

            return root;
        }
    }

    private class LyricListAdapter extends BaseAdapter {
        @Override public int getCount() { return lyricLines.size(); }
        @Override public Object getItem(int p) { return lyricLines.get(p); }
        @Override public long getItemId(int p) { return p; }
        @Override public View getView(int pos, View convert, ViewGroup parent) {
            TextView tv = (convert instanceof TextView) ? (TextView) convert : new TextView(MainActivity.this);
            tv.setPadding(dp(10), dp(8), dp(10), dp(8));
            tv.setText(lyricLines.get(pos));
            boolean active = (pos == activeLyricIdx);
            tv.setTextColor(active ? ACCENT : FG_SECONDARY);
            tv.setTextSize(active ? 17 : 14);
            tv.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            return tv;
        }
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacks(pcWindowsPoller);
        io.shutdownNow();
        super.onDestroy();
    }
}
