// LokalFM Client Application (SyncFM-inspired UI + Spotify Queue, Autoplay, Sleep Timer, Trend/Year Sort)

const audio = document.getElementById('audio-engine');

const state = {
  view: 'home',
  activePlaylistId: null,
  activeMoodId: 'trending',
  libraryFilter: 'all',
  drawerTab: 'queue',
  sheetTab: 'player',
  drawerOpen: window.innerWidth >= 1280,
  trackRetryCount: 0,

  // Sorting & Filtering (Spotify-style trend + release year)
  homeSort: 'trend',
  homeYear: 'all',
  librarySort: 'trend',
  libraryYear: 'all',
  playlistSort: 'default',
  playlistYear: 'all',
  searchSort: 'trend',
  searchYear: 'all',
  searchType: 'all', // 'all' | 'song' | 'artist' | 'album' | 'playlist' | 'local'

  homeData: null,
  playlists: [],
  availableYears: [],
  health: null,

  // Search & History
  searchQuery: '',
  searchHistory: [],
  searchResults: { local: [], remote: [], artists: [], albums: [], playlists: [], warning: '' },
  searchLoading: false,

  // Playback + Spotify-style Queue (currentTrack + priorityQueue + contextQueue)
  // priorityIds tracks items explicitly added via "Play Next" / "Add to Queue"
  // autoIds tracks items appended by Autoplay
  queue: [],
  queueIndex: -1,
  priorityIds: new Set(),
  autoIds: new Set(),
  currentTrack: null,
  isPlaying: false,
  isBuffering: false,
  shuffle: false,
  repeat: 'off', // 'off' | 'all' | 'one'
  autoplay: true,
  loadingAutoplay: false,
  volume: 80,
  baseVolume: 80,
  isMuted: false,
  isDucked: false,
  autoPausedByRule: false,
  prefetchedId: null,

  // Sleep Timer
  sleepMode: null, // null | 'countdown' | 'end_of_track'
  sleepEndsAt: 0,
  sleepInterval: null,
  sleepFading: false,

  // Lyrics
  lyricsTrackId: null,
  lyricsData: null,
  parsedLrc: [],
  activeLyricIdx: -1,

  // Windows & Devices
  windows: { status: 'connecting', enabled: true, activeApp: null, openApps: [], history: [], rules: [] },
  devices: [],
  myDeviceId: null,
  remoteTargetDeviceId: null,
  ws: null
};

const trackListsRegistry = new Map();
let suggestTimer = null;
let dragQueueIndex = null;
let searchAbort = null;
let suggestAbort = null;
let wsReconnectTimer = null;
let wsRetryDelay = 1000;
let lastProgressSec = -1;
let lastProgressDur = -1;
let lastProgressPct = -1;

// =========================================================================
// Utilities
// =========================================================================

function esc(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function fmtTime(sec) {
  if (!Number.isFinite(sec) || sec < 0) return '0:00';
  const s = Math.floor(sec);
  const m = Math.floor(s / 60);
  const r = s % 60;
  return `${m}:${r < 10 ? '0' : ''}${r}`;
}

function fmtBytes(bytes) {
  if (!bytes) return '0 MB';
  const mb = bytes / (1024 * 1024);
  return mb >= 1024 ? `${(mb / 1024).toFixed(2)} GB` : `${mb.toFixed(1)} MB`;
}

function toast(msg, isError = false) {
  const stack = document.getElementById('toast-stack');
  while (stack.children.length >= 3) stack.firstElementChild?.remove();
  const el = document.createElement('div');
  el.className = `toast${isError ? ' is-error' : ''}`;
  el.textContent = msg;
  stack.appendChild(el);
  setTimeout(() => {
    el.style.opacity = '0';
    setTimeout(() => el.remove(), 220);
  }, 3400);
}

async function api(url, opts = {}) {
  const res = await fetch(url, {
    headers: { 'Content-Type': 'application/json', ...(opts.headers || {}) },
    ...opts
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `Permintaan gagal (${res.status})`);
  return data;
}

function parseLrc(lrc) {
  if (!lrc) return [];
  const lines = [];
  for (const raw of lrc.split('\n')) {
    const m = /^\[(\d{1,2}):(\d{2})(?:\.(\d{1,3}))?\]\s*(.*)$/.exec(raw.trim());
    if (!m) continue;
    const min = Number(m[1]);
    const sec = Number(m[2]);
    const ms = m[3] ? Number(m[3].padEnd(3, '0')) : 0;
    const text = m[4].trim();
    if (text) lines.push({ time: min * 60 + sec + ms / 1000, text });
  }
  return lines.sort((a, b) => a.time - b.time);
}

function getThumbSrc(track) {
  if (!track) return '/icon.svg';
  return track.thumbProxyUrl || track.thumbnailUrl || '/icon.svg';
}

function persistState() {
  try {
    localStorage.setItem('lokalfm-player', JSON.stringify({
      queue: state.queue.slice(0, 120),
      queueIndex: state.queueIndex,
      priorityIds: [...state.priorityIds],
      autoIds: [...state.autoIds],
      volume: state.baseVolume,
      shuffle: state.shuffle,
      repeat: state.repeat,
      autoplay: state.autoplay,
      searchHistory: state.searchHistory.slice(0, 10)
    }));
  } catch {}
}

function restoreState() {
  try {
    const raw = JSON.parse(localStorage.getItem('lokalfm-player') || 'null');
    if (!raw) return;
    if (Array.isArray(raw.queue) && raw.queue.length > 0) {
      state.queue = raw.queue;
      state.queueIndex = Math.max(0, Math.min(raw.queue.length - 1, raw.queueIndex || 0));
      state.currentTrack = state.queue[state.queueIndex] || null;
    }
    if (Array.isArray(raw.priorityIds)) state.priorityIds = new Set(raw.priorityIds);
    if (Array.isArray(raw.autoIds)) state.autoIds = new Set(raw.autoIds);
    if (Number.isFinite(raw.volume)) {
      state.volume = raw.volume;
      state.baseVolume = raw.volume;
    }
    state.shuffle = Boolean(raw.shuffle);
    if (['off', 'all', 'one'].includes(raw.repeat)) state.repeat = raw.repeat;
    if (typeof raw.autoplay === 'boolean') state.autoplay = raw.autoplay;
    if (Array.isArray(raw.searchHistory)) state.searchHistory = raw.searchHistory;
  } catch {}
}

function saveSearchHistory(q) {
  const clean = q.trim();
  if (!clean) return;
  state.searchHistory = [clean, ...state.searchHistory.filter(x => x.toLowerCase() !== clean.toLowerCase())].slice(0, 8);
  persistState();
}

// =========================================================================
// Sleep Timer (Spotify-style presets + End of Track + 5s smooth fade-out)
// =========================================================================

function startSleepTimer(mode, minutes = 0) {
  cancelSleepTimer(true);
  state.sleepMode = mode;
  state.sleepFading = false;

  if (mode === 'end_of_track') {
    toast('Sleep Timer: musik berhenti setelah lagu ini selesai.');
    renderSleepUI();
    return;
  }

  const ms = Math.max(1, Number(minutes)) * 60 * 1000;
  state.sleepEndsAt = Date.now() + ms;
  toast(`Sleep Timer aktif selama ${minutes} menit.`);
  renderSleepUI();

  state.sleepInterval = setInterval(() => {
    if (state.sleepMode !== 'countdown') return;
    const remMs = state.sleepEndsAt - Date.now();
    if (remMs <= 0) {
      finishSleepTimer();
      return;
    }
    // Gentle 5-second fade-out before pausing
    if (remMs <= 5000 && state.isPlaying && !state.isMuted) {
      state.sleepFading = true;
      const ratio = Math.max(0.05, remMs / 5000);
      audio.volume = Math.max(0, Math.min(1, (state.baseVolume / 100) * ratio));
    }
    renderSleepUI();
  }, 500);
}

function finishSleepTimer() {
  cancelSleepTimer(true);
  if (!audio.paused) {
    audio.pause();
  }
  state.isPlaying = false;
  // Restore volume back to baseVolume for next listening session
  state.volume = state.baseVolume;
  applyAudioVolume();
  renderPlayerUI();
  renderSleepUI();
  toast('Sleep Timer selesai. Pemutaran dijeda.');
}

function cancelSleepTimer(silent = false) {
  if (state.sleepInterval) {
    clearInterval(state.sleepInterval);
    state.sleepInterval = null;
  }
  const wasActive = Boolean(state.sleepMode);
  state.sleepMode = null;
  state.sleepEndsAt = 0;
  if (state.sleepFading) {
    state.sleepFading = false;
    state.volume = state.baseVolume;
    applyAudioVolume();
  }
  renderSleepUI();
  if (wasActive && !silent) toast('Sleep Timer dibatalkan.');
}

function renderSleepUI() {
  const pill = document.getElementById('btn-sleep-pill');
  const pillText = document.getElementById('sleep-pill-text');
  const btnDesktop = document.getElementById('btn-sleep-timer');
  const btnSheet = document.getElementById('btn-sheet-sleep');
  const btnSheetLabel = document.getElementById('btn-sheet-sleep-label');

  if (!state.sleepMode) {
    pill.hidden = true;
    btnDesktop?.classList.remove('is-amber');
    btnSheet?.classList.remove('is-amber');
    if (btnSheetLabel) {
      btnSheetLabel.classList.remove('is-active');
      btnSheetLabel.textContent = 'Sleep Timer';
    }
    return;
  }

  let label = 'Akhir lagu';
  if (state.sleepMode === 'countdown') {
    const remSec = Math.max(0, Math.ceil((state.sleepEndsAt - Date.now()) / 1000));
    label = fmtTime(remSec);
  }

  pill.hidden = false;
  pillText.textContent = label;
  btnDesktop?.classList.add('is-amber');
  btnSheet?.classList.add('is-amber');
  if (btnSheetLabel) {
    btnSheetLabel.classList.add('is-active');
    btnSheetLabel.textContent = `Sleep: ${label}`;
  }
}

function openSleepTimerModal() {
  const activeText = state.sleepMode === 'end_of_track'
    ? 'Aktif: berhenti di akhir lagu ini'
    : (state.sleepMode === 'countdown'
      ? `Aktif: sisa ${fmtTime(Math.max(0, Math.ceil((state.sleepEndsAt - Date.now()) / 1000)))}`
      : 'Tidak aktif');

  openModal(`
    <div class="modal-head">
      <h2 class="modal-title">Sleep Timer</h2>
      <button type="button" class="icon-btn-sm" data-close-modal="1" aria-label="Tutup">✕</button>
    </div>
    <p style="margin:0 0 12px;font-size:0.82rem;color:var(--muted-fg)">Status saat ini: <strong class="mono">${esc(activeText)}</strong>. Audio akan fade-out halus 5 detik sebelum berhenti.</p>
    <div class="sleep-grid">
      ${[5, 10, 15, 30, 45, 60].map(m => `
        <button type="button" class="btn" data-set-sleep="${m}">${m === 60 ? '1 Jam' : `${m} Menit`}</button>
      `).join('')}
      <button type="button" class="btn" style="grid-column:1 / -1" data-set-sleep="end_of_track">Berhenti di Akhir Lagu Ini</button>
    </div>
    <form id="form-custom-sleep" style="display:flex;gap:8px;margin-top:8px">
      <input type="number" id="custom-sleep-min" min="1" max="480" placeholder="Custom menit (mis. 20)" style="flex:1;height:36px;padding:0 10px;border:1px solid var(--border);border-radius:var(--radius-md);background:var(--surface)" required />
      <button type="submit" class="btn btn-primary btn-sm">Mulai</button>
    </form>
    ${state.sleepMode ? `
      <div class="modal-footer">
        <button type="button" class="btn btn-danger" id="btn-cancel-sleep">Matikan Sleep Timer</button>
      </div>
    ` : ''}
  `);

  document.getElementById('form-custom-sleep')?.addEventListener('submit', e => {
    e.preventDefault();
    const min = Number(document.getElementById('custom-sleep-min').value);
    if (min > 0) {
      startSleepTimer('countdown', min);
      closeModal();
    }
  });
  document.getElementById('btn-cancel-sleep')?.addEventListener('click', () => {
    cancelSleepTimer(false);
    closeModal();
  });
}

// =========================================================================
// Audio Engine, Media Session API, Spotify Queue & Autoplay
// =========================================================================

function updateMediaSession(track) {
  if (!('mediaSession' in navigator) || !track) return;
  try {
    const absArt = new URL(getThumbSrc(track), window.location.origin).href;
    navigator.mediaSession.metadata = new MediaMetadata({
      title: track.title || 'LokalFM',
      artist: track.artist || 'Unknown Artist',
      album: track.album || 'LokalFM',
      artwork: [
        { src: absArt, sizes: '96x96', type: 'image/jpeg' },
        { src: absArt, sizes: '256x256', type: 'image/jpeg' },
        { src: absArt, sizes: '512x512', type: 'image/jpeg' }
      ]
    });
    navigator.mediaSession.playbackState = state.isPlaying ? 'playing' : 'paused';
  } catch {}
}

function updateMediaPosition() {
  if (!('mediaSession' in navigator) || typeof navigator.mediaSession.setPositionState !== 'function') return;
  if (!Number.isFinite(audio.duration) || audio.duration <= 0) return;
  try {
    navigator.mediaSession.setPositionState({
      duration: audio.duration,
      playbackRate: audio.playbackRate || 1,
      position: Math.min(audio.duration, Math.max(0, audio.currentTime || 0))
    });
  } catch {}
}

function registerMediaSessionHandlers() {
  if (!('mediaSession' in navigator)) return;
  const bind = (action, fn) => {
    try { navigator.mediaSession.setActionHandler(action, fn); } catch {}
  };
  bind('play', () => togglePlayPause(true));
  bind('pause', () => togglePlayPause(false));
  bind('previoustrack', () => playPrevious());
  bind('nexttrack', () => playNext(false));
  bind('seekbackward', d => seekTo(Math.max(0, audio.currentTime - (d?.seekOffset || 10))));
  bind('seekforward', d => seekTo(Math.min(audio.duration || 0, audio.currentTime + (d?.seekOffset || 10))));
  bind('seekto', d => { if (d && Number.isFinite(d.seekTime)) seekTo(d.seekTime); });
  bind('stop', () => { audio.pause(); state.isPlaying = false; renderPlayerUI(); });
}

function applyAudioVolume() {
  const effective = state.isMuted ? 0 : Math.max(0, Math.min(100, state.volume)) / 100;
  audio.volume = effective;
  const volBar = document.getElementById('volume-bar');
  if (volBar) volBar.value = String(Math.round(state.volume));
}

function setQueueAndPlay(tracks, startIndex = 0) {
  if (!Array.isArray(tracks) || tracks.length === 0) return;
  if (state.remoteTargetDeviceId) {
    sendWs({
      type: 'remote:command',
      targetDeviceId: state.remoteTargetDeviceId,
      command: 'play_tracks',
      payload: { tracks, startIndex }
    });
    toast('Perintah putar dikirim ke perangkat target.');
    return;
  }

  state.queue = tracks.map(t => ({ ...t }));
  state.queueIndex = Math.max(0, Math.min(tracks.length - 1, startIndex));
  state.priorityIds.clear();
  state.autoIds.clear();
  persistState();
  playTrackAt(state.queueIndex);

  // If user played a single track and Autoplay is ON, pre-populate similar Autoplay songs right away!
  if (state.queue.length === 1 && state.autoplay) {
    fetchAutoplayTracks(state.queue[0], false);
  }
}

// Spotify-style "Play Next" (inserts right after current song in Priority Queue) or "Add to Queue" (at end of Priority Queue)
function addToQueue(track, playNextFlag = false) {
  if (!track) return;
  if (state.queue.length === 0) {
    setQueueAndPlay([track], 0);
    return;
  }
  const clone = { ...track };
  state.priorityIds.add(clone.id);
  state.autoIds.delete(clone.id);

  if (playNextFlag) {
    state.queue.splice(state.queueIndex + 1, 0, clone);
    toast(`"${track.title}" akan diputar berikutnya.`);
  } else {
    // Insert right after existing priority queue items (just like Spotify's "Next in Queue")
    let insertIdx = state.queueIndex + 1;
    while (insertIdx < state.queue.length && state.priorityIds.has(state.queue[insertIdx].id)) {
      insertIdx++;
    }
    state.queue.splice(insertIdx, 0, clone);
    toast(`"${track.title}" ditambahkan ke antrean.`);
  }
  persistState();
  renderDrawer();
  renderSheetAux();
}

function moveQueueItem(fromIdx, toIdx) {
  if (fromIdx === toIdx || fromIdx <= state.queueIndex || toIdx <= state.queueIndex) return;
  if (fromIdx < 0 || fromIdx >= state.queue.length || toIdx < 0 || toIdx >= state.queue.length) return;
  const [item] = state.queue.splice(fromIdx, 1);
  state.queue.splice(toIdx, 0, item);
  persistState();
  renderDrawer();
  renderSheetAux();
}

async function fetchAutoplayTracks(seedTrack, playWhenReady = false) {
  if (!seedTrack?.videoId || state.loadingAutoplay) return false;
  state.loadingAutoplay = true;
  renderDrawer();
  try {
    const data = await api(`/api/radio/${encodeURIComponent(seedTrack.videoId)}`);
    const existingIds = new Set(state.queue.map(t => t.id));
    const fresh = (data.tracks || []).filter(t => !existingIds.has(t.id));
    if (fresh.length > 0) {
      for (const t of fresh) state.autoIds.add(t.id);
      state.queue.push(...fresh);
      persistState();
      if (playWhenReady) {
        state.loadingAutoplay = false;
        await playTrackAt(state.queueIndex + 1);
        return true;
      }
    }
  } catch {}
  state.loadingAutoplay = false;
  renderDrawer();
  renderSheetAux();
  return false;
}

async function playTrackAt(index, isRetry = false) {
  if (index < 0 || index >= state.queue.length) return;
  state.queueIndex = index;
  const track = state.queue[index];
  state.currentTrack = track;
  state.priorityIds.delete(track.id);
  state.isBuffering = true;
  state.prefetchedId = null;
  state.autoPausedByRule = false;
  if (!isRetry) state.trackRetryCount = 0;
  persistState();

  const streamUrl = `/api/stream/${encodeURIComponent(track.id)}${isRetry ? '?retry=1' : ''}`;
  audio.src = streamUrl;
  applyAudioVolume();
  renderPlayerUI();
  renderDrawer();
  renderSheetAux();
  highlightPlayingRows();
  updateMediaSession(track);
  loadLyricsForTrack(track);

  try {
    await audio.play();
    state.isPlaying = true;
    state.isBuffering = false;
    state.trackRetryCount = 0;
    updateMediaSession(track);
    updateMediaPosition();
    broadcastPlayerState();
  } catch (err) {
    state.isBuffering = false;
    state.isPlaying = false;
    if (err.name === 'AbortError') return;
    // Automatic transparent retry once before showing error
    if (!isRetry && state.trackRetryCount < 1 && state.currentTrack?.id === track.id) {
      state.trackRetryCount = 1;
      setTimeout(() => {
        if (state.currentTrack?.id === track.id) playTrackAt(index, true);
      }, 600);
      return;
    }
    toast(`Gagal memutar "${track.title}": ${err.message}`, true);
  }
  renderPlayerUI();

  if (state.autoplay && state.queue.length - 1 - state.queueIndex <= 1) {
    fetchAutoplayTracks(track, false);
  }
}

async function togglePlayPause(forcePlay = null) {
  if (state.remoteTargetDeviceId) {
    sendWs({
      type: 'remote:command',
      targetDeviceId: state.remoteTargetDeviceId,
      command: forcePlay === null ? 'toggle_play' : (forcePlay ? 'play' : 'pause')
    });
    return;
  }

  if (!state.currentTrack) {
    if (state.queue.length > 0) return playTrackAt(0);
    const first = state.homeData?.trending?.[0] || state.homeData?.featured?.[0];
    if (first) return setQueueAndPlay(state.homeData.trending?.length ? state.homeData.trending : state.homeData.featured, 0);
    toast('Belum ada lagu di antrean.');
    return;
  }

  if (!audio.src || audio.src === window.location.href) {
    return playTrackAt(state.queueIndex >= 0 ? state.queueIndex : 0);
  }

  const shouldPlay = forcePlay === null ? audio.paused : forcePlay;
  if (shouldPlay) {
    try {
      await audio.play();
      state.isPlaying = true;
      state.autoPausedByRule = false;
    } catch (err) {
      toast(`Tidak bisa melanjutkan pemutaran: ${err.message}`, true);
    }
  } else {
    audio.pause();
    state.isPlaying = false;
  }
  updateMediaSession(state.currentTrack);
  updateMediaPosition();
  broadcastPlayerState();
  renderPlayerUI();
}

function seekTo(sec) {
  if (!Number.isFinite(sec)) return;
  if (Number.isFinite(audio.duration) && audio.duration > 0) {
    audio.currentTime = Math.max(0, Math.min(audio.duration, sec));
    updateMediaPosition();
    syncLyricsHighlight();
  }
}

async function playNext(fromAutoEnd = false) {
  if (state.remoteTargetDeviceId && !fromAutoEnd) {
    sendWs({ type: 'remote:command', targetDeviceId: state.remoteTargetDeviceId, command: 'next' });
    return;
  }
  if (fromAutoEnd && state.sleepMode === 'end_of_track') {
    finishSleepTimer();
    return;
  }
  if (state.queue.length === 0) return;

  if (fromAutoEnd && state.repeat === 'one') {
    audio.currentTime = 0;
    audio.play().catch(() => {});
    return;
  }

  // Always honor Priority Queue ("Next in Queue") even when Shuffle is ON (just like Spotify!)
  const nextItem = state.queue[state.queueIndex + 1];
  if (nextItem && state.priorityIds.has(nextItem.id)) {
    return playTrackAt(state.queueIndex + 1);
  }

  if (state.shuffle && state.queue.length > 1) {
    let nextIdx = state.queueIndex;
    while (nextIdx === state.queueIndex) {
      nextIdx = Math.floor(Math.random() * state.queue.length);
    }
    return playTrackAt(nextIdx);
  }

  if (state.queueIndex + 1 < state.queue.length) {
    return playTrackAt(state.queueIndex + 1);
  }

  if (state.repeat === 'all') {
    return playTrackAt(0);
  }

  if (state.autoplay && state.currentTrack?.videoId) {
    const ok = await fetchAutoplayTracks(state.currentTrack, true);
    if (ok) return;
  }

  state.isPlaying = false;
  renderPlayerUI();
}

function playPrevious() {
  if (state.remoteTargetDeviceId) {
    sendWs({ type: 'remote:command', targetDeviceId: state.remoteTargetDeviceId, command: 'prev' });
    return;
  }
  if (audio.currentTime > 3) {
    seekTo(0);
    return;
  }
  if (state.queueIndex > 0) {
    playTrackAt(state.queueIndex - 1);
  } else if (state.repeat === 'all' && state.queue.length > 0) {
    playTrackAt(state.queue.length - 1);
  }
}

function prefetchNextIfNeeded() {
  if (!state.isPlaying || state.queue.length === 0) return;
  const next = state.queue[state.queueIndex + 1];
  if (!next || state.prefetchedId === next.id || next.isCached) return;
  state.prefetchedId = next.id;
  fetch(`/api/prefetch/${encodeURIComponent(next.id)}`, { method: 'POST' }).catch(() => {});
}

audio.addEventListener('loadedmetadata', () => { updateMediaPosition(); renderProgressUI(); });
audio.addEventListener('timeupdate', () => {
  renderProgressUI();
  syncLyricsHighlight();
  if (Number.isFinite(audio.duration) && audio.duration - audio.currentTime <= 25) {
    prefetchNextIfNeeded();
  }
});
audio.addEventListener('playing', () => {
  state.isPlaying = true;
  state.isBuffering = false;
  updateMediaSession(state.currentTrack);
  updateMediaPosition();
  broadcastPlayerState();
  renderPlayerUI();
});
audio.addEventListener('pause', () => {
  state.isPlaying = false;
  updateMediaSession(state.currentTrack);
  broadcastPlayerState();
  renderPlayerUI();
});
audio.addEventListener('waiting', () => { state.isBuffering = true; renderPlayerUI(); });
audio.addEventListener('ended', () => { playNext(true); });
audio.addEventListener('error', () => {
  state.isBuffering = false;
  state.isPlaying = false;
  renderPlayerUI();
  if (!state.currentTrack) return;
  if (state.trackRetryCount < 1) {
    state.trackRetryCount = 1;
    const retryIdx = state.queueIndex;
    const targetId = state.currentTrack.id;
    setTimeout(() => {
      if (state.currentTrack?.id === targetId) playTrackAt(retryIdx, true);
    }, 600);
    return;
  }
  toast(`Stream bermasalah untuk "${state.currentTrack.title}". Melompat ke lagu berikutnya.`, true);
  setTimeout(() => { if (state.queueIndex + 1 < state.queue.length) playNext(false); }, 1400);
});

// =========================================================================
// Lyrics
// =========================================================================

async function loadLyricsForTrack(track) {
  if (!track || state.lyricsTrackId === track.id) return;
  state.lyricsTrackId = track.id;
  state.lyricsData = { loading: true };
  state.parsedLrc = [];
  state.activeLyricIdx = -1;
  renderDrawer();
  renderSheetAux();

  try {
    const data = await api(`/api/lyrics/${encodeURIComponent(track.id)}`);
    if (state.lyricsTrackId !== track.id) return;
    state.lyricsData = data;
    state.parsedLrc = parseLrc(data.syncedLrc);
  } catch (err) {
    if (state.lyricsTrackId !== track.id) return;
    state.lyricsData = { error: err.message };
  }
  renderDrawer();
  renderSheetAux();
}

function syncLyricsHighlight() {
  if (state.parsedLrc.length === 0) return;
  const t = audio.currentTime || 0;
  let idx = -1;
  for (let i = 0; i < state.parsedLrc.length; i++) {
    if (t >= state.parsedLrc[i].time) idx = i;
    else break;
  }
  if (idx === state.activeLyricIdx) return;
  state.activeLyricIdx = idx;

  document.querySelectorAll('.lyric-line').forEach(el => {
    const active = Number(el.dataset.lrcIdx) === idx;
    el.classList.toggle('is-active', active);
    if (active) el.scrollIntoView({ behavior: 'smooth', block: 'center' });
  });
}

// =========================================================================
// WebSocket (Windows Integration + Device Connect)
// =========================================================================

function detectDeviceIdentity() {
  const ua = navigator.userAgent || '';
  if (/Android/i.test(ua)) return { name: 'HP Android', platform: 'android' };
  if (/iPhone|iPad/i.test(ua)) return { name: 'iPhone / iPad', platform: 'ios' };
  if (/Windows/i.test(ua)) return { name: 'Windows PC', platform: 'windows' };
  return { name: 'Browser', platform: 'web' };
}

function sendWs(payload) {
  if (state.ws && state.ws.readyState === WebSocket.OPEN) {
    state.ws.send(JSON.stringify(payload));
  }
}

function broadcastPlayerState() {
  sendWs({
    type: 'player:state',
    isPlaying: state.isPlaying,
    trackId: state.currentTrack?.id || '',
    trackTitle: state.currentTrack?.title || '',
    trackArtist: state.currentTrack?.artist || '',
    currentTime: audio.currentTime || 0,
    duration: audio.duration || 0,
    volume: state.volume
  });
}

function connectWebSocket() {
  if (state.ws && (state.ws.readyState === WebSocket.OPEN || state.ws.readyState === WebSocket.CONNECTING)) {
    return;
  }
  if (wsReconnectTimer) {
    clearTimeout(wsReconnectTimer);
    wsReconnectTimer = null;
  }
  const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
  const ws = new WebSocket(`${proto}//${window.location.host}/ws`);
  state.ws = ws;

  ws.addEventListener('open', () => {
    wsRetryDelay = 1000;
    sendWs({ type: 'device:hello', ...detectDeviceIdentity() });
    broadcastPlayerState();
  });

  ws.addEventListener('message', async ev => {
    try {
      const msg = JSON.parse(ev.data);
      if (msg.type === 'welcome') {
        state.myDeviceId = msg.deviceId;
        if (msg.windows) {
          state.windows = { ...state.windows, ...msg.windows };
          renderWindowsHeaderPill();
        }
        if (msg.devices) state.devices = msg.devices;
      } else if (msg.type === 'windows:state' && msg.state) {
        state.windows = { ...state.windows, ...msg.state };
        renderWindowsHeaderPill();
        // Avoid destroying user input inside Windows form during periodic open_apps updates
        const activeTag = (document.activeElement?.tagName || '').toLowerCase();
        if (state.view === 'windows' && activeTag !== 'input' && activeTag !== 'select') {
          renderCurrentView();
        }
      } else if (msg.type === 'windows:rule_triggered' && msg.event) {
        await executeWindowsRule(msg.event);
      } else if (msg.type === 'windows:rule_cleared' && msg.info) {
        restoreFromWindowsRule(msg.info);
      } else if (msg.type === 'devices:list' && Array.isArray(msg.devices)) {
        state.devices = msg.devices;
        if (state.view === 'connect') renderCurrentView();
      } else if (msg.type === 'remote:command') {
        handleIncomingRemoteCommand(msg.command, msg.payload || {});
      }
    } catch {}
  });

  ws.addEventListener('close', () => {
    if (state.ws === ws) state.ws = null;
    const wait = wsRetryDelay;
    wsRetryDelay = Math.min(15_000, wsRetryDelay * 2);
    wsReconnectTimer = setTimeout(connectWebSocket, wait);
  });
}

window.addEventListener('online', () => {
  wsRetryDelay = 1000;
  connectWebSocket();
});

async function executeWindowsRule(ev) {
  if (state.remoteTargetDeviceId) return;
  const appName = ev.app?.processName || 'Windows';

  if (ev.action === 'pause') {
    if (state.isPlaying) {
      audio.pause();
      state.autoPausedByRule = true;
      toast(`Windows (${appName}): pemutaran dijeda otomatis.`);
    }
  } else if (ev.action === 'duck') {
    if (!state.isDucked) {
      state.baseVolume = state.volume;
      state.isDucked = true;
    }
    state.volume = Number(ev.targetVolume ?? 25);
    applyAudioVolume();
    toast(`Windows (${appName}): volume diturunkan ke ${state.volume}%.`);
  } else if (ev.action === 'volume') {
    state.volume = Number(ev.targetVolume ?? 60);
    state.baseVolume = state.volume;
    state.isDucked = false;
    applyAudioVolume();
    toast(`Windows (${appName}): volume diatur ke ${state.volume}%.`);
  } else if (ev.action === 'switch_playlist' && ev.targetPlaylistId) {
    try {
      const pl = await api(`/api/playlists/${encodeURIComponent(ev.targetPlaylistId)}`);
      if (pl.tracks?.length > 0) {
        if (Number(ev.targetVolume) > 0) {
          state.volume = Number(ev.targetVolume);
          applyAudioVolume();
        }
        setQueueAndPlay(pl.tracks, 0);
        toast(`Windows (${appName}): beralih ke playlist "${pl.name}".`);
      }
    } catch {}
  }
}

function restoreFromWindowsRule(info) {
  if (info.previousAction === 'duck' && state.isDucked) {
    state.volume = state.baseVolume;
    state.isDucked = false;
    applyAudioVolume();
  } else if (info.previousAction === 'pause' && state.autoPausedByRule) {
    state.autoPausedByRule = false;
    audio.play().catch(() => {});
  }
}

function handleIncomingRemoteCommand(command, payload) {
  if (command === 'toggle_play') togglePlayPause();
  else if (command === 'play') togglePlayPause(true);
  else if (command === 'pause') togglePlayPause(false);
  else if (command === 'next') playNext(false);
  else if (command === 'prev') playPrevious();
  else if (command === 'play_tracks' && Array.isArray(payload.tracks)) {
    state.remoteTargetDeviceId = null;
    setQueueAndPlay(payload.tracks, payload.startIndex || 0);
  }
}

// =========================================================================
// Shared UI Helpers (Sort Toolbar, Track List, Queue, Lyrics)
// =========================================================================

function sortToolbarHTML({ scope, sortValue, yearValue }) {
  const sortOptions = [
    ['trend', 'Trending / Populer'],
    ['year_desc', 'Tahun Terbaru'],
    ['year_asc', 'Tahun Terlama'],
    ['plays', 'Sering Diputar'],
    ['title', 'Judul A-Z'],
    ['duration', 'Durasi']
  ];
  if (scope === 'playlist' || scope === 'search') {
    sortOptions.unshift(['default', 'Urutan Asli']);
  }

  const years = state.availableYears || [];
  const yearOptions = [
    ['all', 'Semua Tahun'],
    ['2025-2026', '2025 - 2026'],
    ['2020-2024', '2020 - 2024'],
    ['2010s', '2010-an'],
    ['2000s', '2000-an'],
    ['classic', 'Klasik (< 2000)'],
    ...years.slice(0, 10).map(y => [String(y), `Tahun ${y}`])
  ];

  return `
    <div class="sort-toolbar">
      <div class="sort-group">
        <span class="sort-label">Urutkan:</span>
        <select class="select-compact" data-sort-scope="${esc(scope)}" aria-label="Urutkan lagu">
          ${sortOptions.map(([v, lbl]) => `<option value="${v}" ${sortValue === v ? 'selected' : ''}>${lbl}</option>`).join('')}
        </select>
      </div>
      <div class="sort-group">
        <span class="sort-label">Tahun:</span>
        <select class="select-compact" data-year-scope="${esc(scope)}" aria-label="Filter tahun rilis">
          ${yearOptions.map(([v, lbl]) => `<option value="${v}" ${yearValue === v ? 'selected' : ''}>${lbl}</option>`).join('')}
        </select>
      </div>
    </div>
  `;
}

function trackListHTML(tracks, listKey = 'default', { showRemoveFromPlaylistId = null } = {}) {
  if (!tracks || tracks.length === 0) {
    return `<div class="state-box"><h3>Tidak ada lagu ditemukan</h3><p>Ubah filter tahun/pencarian atau klik "Scrape & Perbarui" untuk menambah katalog.</p></div>`;
  }
  const curId = state.currentTrack?.id;
  return `<div class="track-list" data-track-list="${esc(listKey)}">` + tracks.map((t, i) => `
    <div class="track-row ${t.id === curId ? 'is-playing' : ''}" data-track-row-id="${esc(t.id)}">
      <div class="track-idx mono">${t.id === curId && state.isPlaying ? '▶' : i + 1}</div>
      <button type="button" class="track-thumb-btn" data-play-index="${i}" data-list-key="${esc(listKey)}" aria-label="Putar ${esc(t.title)}">
        <img src="${esc(getThumbSrc(t))}" alt="" loading="lazy" />
      </button>
      <button type="button" class="track-info" data-play-index="${i}" data-list-key="${esc(listKey)}">
        <div class="track-title">${esc(t.title)}</div>
        <div class="track-sub">
          <span>${esc(t.artist)}${t.album ? ` · ${esc(t.album)}` : ''}</span>
        </div>
      </button>
      <div class="track-badges">
        ${t.releaseYear > 0 ? `<span class="micro-badge mono" title="Tahun rilis">${t.releaseYear}</span>` : ''}
        ${t.trendLabel ? `<span class="micro-badge is-sky mono" title="Popularitas / plays">${esc(t.trendLabel)}</span>` : ''}
        ${t.isLocalFile ? `<span class="micro-badge is-emerald">File Lokal</span>` : ''}
      </div>
      <div class="track-dur mono">${fmtTime(t.durationSec)}</div>
      <div class="track-actions">
        <button type="button" class="icon-btn-sm" data-action-play-next="${esc(t.id)}" data-list-key="${esc(listKey)}" data-index="${i}" title="Putar Berikutnya (Play Next)" aria-label="Putar berikutnya">
          <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2"><polygon points="5 4 15 12 5 20 5 4"/><line x1="19" y1="5" x2="19" y2="19"/></svg>
        </button>
        <button type="button" class="icon-btn-sm" data-action-queue="${esc(t.id)}" data-list-key="${esc(listKey)}" data-index="${i}" title="Tambah ke Antrean" aria-label="Tambah ke antrean">
          <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2"><line x1="12" y1="5" x2="12" y2="19"/><line x1="5" y1="12" x2="19" y2="12"/></svg>
        </button>
        <button type="button" class="icon-btn-sm ${t.isLiked ? 'is-liked' : ''}" data-action-like="${esc(t.id)}" title="Sukai" aria-label="Sukai lagu">
          <svg viewBox="0 0 24 24" width="15" height="15" fill="${t.isLiked ? 'currentColor' : 'none'}" stroke="currentColor" stroke-width="2"><path d="M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78z"/></svg>
        </button>
        <button type="button" class="icon-btn-sm" data-action-add-pl="${esc(t.id)}" title="Simpan ke playlist" aria-label="Simpan ke playlist">
          <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2"><path d="M19 21l-7-5-7 5V5a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2z"/></svg>
        </button>
        ${showRemoveFromPlaylistId ? `
          <button type="button" class="icon-btn-sm" data-action-rm-pl="${esc(showRemoveFromPlaylistId)}" data-track-id="${esc(t.id)}" title="Hapus dari playlist" aria-label="Hapus dari playlist">
            <svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2"><path d="M18 6L6 18M6 6l12 12"/></svg>
          </button>
        ` : ''}
      </div>
    </div>
  `).join('') + `</div>`;
}

// Spotify-Style 3-Section Queue (Now Playing + Next in Queue + Up Next / Autoplay)
function queueHTML() {
  const autoHeader = `
    <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;padding:8px 10px;border:1px solid var(--border);border-radius:var(--radius-md);background:var(--sidebar);margin-bottom:12px">
      <div>
        <div style="font-size:0.8rem;font-weight:600">Playlist Autoplay</div>
        <div style="font-size:0.72rem;color:var(--muted-fg)">Otomatis tambah lagu serupa saat habis</div>
      </div>
      <label class="switch" title="Aktifkan Autoplay">
        <input type="checkbox" data-toggle-autoplay="1" ${state.autoplay ? 'checked' : ''} />
        <span class="switch-track"></span>
      </label>
    </div>
  `;

  if (state.queue.length === 0) {
    return autoHeader + `<div class="state-box"><h3>Antrean kosong</h3><p>Putar lagu atau klik + pada lagu mana saja untuk menyusun antrean.</p></div>`;
  }

  const cur = state.queue[state.queueIndex];
  const upcoming = state.queue
    .map((t, idx) => ({ track: t, idx }))
    .filter(item => item.idx > state.queueIndex);

  const priorityItems = upcoming.filter(item => state.priorityIds.has(item.track.id));
  const contextItems = upcoming.filter(item => !state.priorityIds.has(item.track.id));

  const renderQueueRow = ({ track: t, idx }) => `
    <div class="queue-item" draggable="true" data-drag-queue="${idx}">
      <img class="queue-thumb" src="${esc(getThumbSrc(t))}" alt="" loading="lazy" />
      <button type="button" class="queue-meta" data-jump-queue="${idx}">
        <div class="queue-title">${esc(t.title)}</div>
        <div class="queue-artist">
          <span>${esc(t.artist)}</span>
          ${state.autoIds.has(t.id) ? `<span class="micro-badge is-emerald" style="font-size:0.62rem;padding:0 4px">Autoplay</span>` : ''}
        </div>
      </button>
      <div class="queue-btns">
        <button type="button" class="icon-btn-sm" data-move-queue="${idx}" data-dir="-1" title="Geser ke atas" aria-label="Geser ke atas">↑</button>
        <button type="button" class="icon-btn-sm" data-move-queue="${idx}" data-dir="1" title="Geser ke bawah" aria-label="Geser ke bawah">↓</button>
        <button type="button" class="icon-btn-sm" data-rm-queue="${idx}" title="Hapus" aria-label="Hapus dari antrean">✕</button>
      </div>
    </div>
  `;

  return `
    ${autoHeader}
    <div style="display:flex;align-items:center;justify-content:space-between;gap:6px;margin-bottom:8px">
      <span class="mono" style="font-size:0.74rem;color:var(--muted-fg)">${upcoming.length} lagu berikutnya</span>
      <div style="display:flex;gap:5px">
        <button type="button" class="btn btn-sm" data-save-queue-pl="1">Simpan Playlist</button>
        <button type="button" class="btn btn-sm" data-clear-queue="1">Bersihkan</button>
      </div>
    </div>

    ${cur ? `
      <div class="queue-section-title"><span>Sedang Diputar</span></div>
      <div class="queue-item is-current">
        <img class="queue-thumb" src="${esc(getThumbSrc(cur))}" alt="" />
        <div class="queue-meta">
          <div class="queue-title">${esc(cur.title)}</div>
          <div class="queue-artist">${esc(cur.artist)}</div>
        </div>
      </div>
    ` : ''}

    ${priorityItems.length > 0 ? `
      <div class="queue-section-title">
        <span>Berikutnya di Antrean (${priorityItems.length})</span>
        <button type="button" style="font-size:0.72rem;color:var(--muted-fg)" data-clear-priority="1">Hapus</button>
      </div>
      <div style="display:flex;flex-direction:column;gap:2px">
        ${priorityItems.map(renderQueueRow).join('')}
      </div>
    ` : ''}

    <div class="queue-section-title">
      <span>Berikutnya dari Playlist / Autoplay (${contextItems.length})</span>
    </div>
    ${contextItems.length === 0 ? `
      <p style="font-size:0.8rem;color:var(--muted-fg);margin:6px 0">
        ${state.loadingAutoplay ? 'Mencari lagu serupa untuk Autoplay...' : (state.autoplay ? 'Autoplay akan mengisi lagu serupa saat lagu hampir selesai.' : 'Akhir antrean. Aktifkan Autoplay untuk lanjut otomatis.')}
      </p>
    ` : `
      <div style="display:flex;flex-direction:column;gap:2px">
        ${contextItems.map(renderQueueRow).join('')}
      </div>
    `}
  `;
}

function lyricsHTML() {
  if (!state.currentTrack) {
    return `<div class="state-box"><h3>Belum ada lirik</h3><p>Putar sebuah lagu untuk menampilkan lirik tersinkronisasi.</p></div>`;
  }
  if (state.lyricsData?.loading) {
    return `<div class="state-box"><p>Mengambil lirik untuk "${esc(state.currentTrack.title)}"...</p></div>`;
  }
  if (state.lyricsData?.error) {
    return `<div class="alert-box is-error">${esc(state.lyricsData.error)}</div>`;
  }
  if (state.parsedLrc.length > 0) {
    return `<div class="lyrics-wrap">${state.parsedLrc.map((line, i) => `
      <button type="button" class="lyric-line ${i === state.activeLyricIdx ? 'is-active' : ''}" data-lrc-idx="${i}" data-seek-sec="${line.time}">
        ${esc(line.text)}
      </button>
    `).join('')}</div>`;
  }
  if (state.lyricsData?.plainLyrics) {
    return `<div class="lyrics-plain">${esc(state.lyricsData.plainLyrics)}</div>`;
  }
  return `<div class="state-box"><h3>Lirik tidak ditemukan</h3><p>Lagu instrumental atau lirik belum tersedia di LRCLIB.</p></div>`;
}

// =========================================================================
// Renderers
// =========================================================================

function renderWindowsHeaderPill() {
  const pillText = document.getElementById('win-pill-text');
  const pillDot = document.getElementById('win-pill-dot');
  const navDot = document.getElementById('nav-win-dot');
  const app = state.windows.activeApp;
  const isLive = state.windows.enabled && Boolean(app);
  pillDot?.classList.toggle('is-live', isLive);
  navDot?.classList.toggle('is-live', isLive);
  if (!pillText) return;
  if (!state.windows.enabled) pillText.textContent = 'Windows: off';
  else if (app) pillText.textContent = app.processName;
  else pillText.textContent = 'Windows: siaga';
}

function renderSidebar() {
  document.querySelectorAll('.nav-item, .mobile-tab').forEach(btn => {
    btn.classList.toggle('is-active', btn.dataset.view === state.view);
  });

  const list = document.getElementById('sidebar-playlists');
  if (!state.playlists.length) {
    list.innerHTML = `<div style="padding:10px;font-size:0.78rem;color:var(--muted-fg)">Belum ada playlist.</div>`;
  } else {
    list.innerHTML = state.playlists.map(p => `
      <button type="button" class="playlist-nav-item ${state.view === 'playlist' && state.activePlaylistId === p.id ? 'is-active' : ''}" data-open-playlist="${esc(p.id)}">
        <img class="playlist-nav-thumb" src="${esc(p.coverProxyUrl || '/icon.svg')}" alt="" loading="lazy" />
        <div class="playlist-nav-meta">
          <div class="playlist-nav-name">${esc(p.name)}</div>
          <div class="playlist-nav-count">${p.trackCount} lagu</div>
        </div>
      </button>
    `).join('');
  }

  const st = state.homeData?.stats || state.health?.stats;
  if (st) {
    document.getElementById('sidebar-stats').textContent =
      `${st.totalTracks} tracks · PostgreSQL (music)`;
  }
}

function renderPlayerUI() {
  const t = state.currentTrack;
  const art = getThumbSrc(t);
  document.getElementById('player-cover').src = art;
  document.getElementById('sheet-cover').src = art;
  document.getElementById('player-title').textContent = t ? t.title : 'Belum ada lagu diputar';
  document.getElementById('player-artist').textContent = state.isBuffering
    ? `Memuat audio "${t?.title || ''}"...`
    : (t ? t.artist : 'Pilih lagu dari Discover atau Cari');
  document.getElementById('sheet-title').textContent = t ? t.title : 'Belum ada lagu';
  document.getElementById('sheet-artist').textContent = state.isBuffering
    ? 'Menyiapkan stream audio...'
    : (t ? t.artist : 'Pilih lagu untuk mulai memutar');

  const sourceBadge = document.getElementById('player-source-badge');
  if (t) {
    sourceBadge.hidden = false;
    sourceBadge.textContent = t.isLocalFile ? 'FILE LOKAL' : 'RAM STREAM';
    sourceBadge.className = `micro-badge mono${t.isLocalFile ? ' is-emerald' : ' is-sky'}`;
  } else {
    sourceBadge.hidden = true;
  }

  const remoteSub = document.getElementById('sheet-remote-status');
  if (state.remoteTargetDeviceId) {
    const dev = state.devices.find(d => d.id === state.remoteTargetDeviceId);
    remoteSub.textContent = `Remote ke: ${dev?.name || 'Perangkat lain'}`;
  } else {
    remoteSub.textContent = 'PostgreSQL (music) · 0 MB disk cache';
  }

  document.getElementById('icon-spinner').hidden = !state.isBuffering;
  document.getElementById('icon-play').hidden = state.isBuffering || state.isPlaying;
  document.getElementById('icon-pause').hidden = state.isBuffering || !state.isPlaying;
  document.getElementById('sheet-icon-play').hidden = state.isPlaying;
  document.getElementById('sheet-icon-pause').hidden = !state.isPlaying;

  const liked = Boolean(t?.isLiked);
  ['btn-player-like', 'btn-sheet-like'].forEach(id => {
    const el = document.getElementById(id);
    if (!el) return;
    el.classList.toggle('is-liked', liked);
    const svg = el.querySelector('svg');
    if (svg) svg.setAttribute('fill', liked ? 'currentColor' : 'none');
  });

  ['btn-shuffle', 'btn-sheet-shuffle'].forEach(id => {
    document.getElementById(id)?.classList.toggle('is-emerald', state.shuffle);
  });

  ['btn-repeat', 'btn-sheet-repeat'].forEach(id => {
    const el = document.getElementById(id);
    if (!el) return;
    el.classList.toggle('is-emerald', state.repeat !== 'off');
    el.title = state.repeat === 'off' ? 'Repeat: Off' : (state.repeat === 'all' ? 'Repeat: All' : 'Repeat: One');
  });

  document.getElementById('btn-autoplay')?.classList.toggle('is-active', state.autoplay);
  document.getElementById('autoplay-dot')?.classList.toggle('is-live', state.autoplay);
  document.getElementById('btn-sheet-autoplay')?.classList.toggle('is-active', state.autoplay);
  document.getElementById('sheet-autoplay-dot')?.classList.toggle('is-live', state.autoplay);

  applyAudioVolume();
  renderSleepUI();
}

function renderProgressUI() {
  const cur = audio.currentTime || 0;
  const dur = Number.isFinite(audio.duration) && audio.duration > 0 ? audio.duration : (state.currentTrack?.durationSec || 0);
  const curInt = Math.floor(cur);
  const durInt = Math.floor(dur);
  const pct = dur > 0 ? Math.min(100, (cur / dur) * 100) : 0;

  // Avoid redundant DOM text mutations on ~4Hz timeupdate
  if (curInt !== lastProgressSec) {
    lastProgressSec = curInt;
    const label = fmtTime(cur);
    document.getElementById('time-current').textContent = label;
    document.getElementById('sheet-time-cur').textContent = label;
  }
  if (durInt !== lastProgressDur) {
    lastProgressDur = durInt;
    const label = fmtTime(dur);
    document.getElementById('time-duration').textContent = label;
    document.getElementById('sheet-time-dur').textContent = label;
  }
  if (Math.abs(pct - lastProgressPct) >= 0.15 || pct === 0 || pct === 100) {
    lastProgressPct = pct;
    const pctStr = pct.toFixed(2);
    document.getElementById('seek-bar').value = pctStr;
    document.getElementById('player-top-fill').style.width = `${pctStr}%`;
    document.getElementById('sheet-seek-bar').value = pctStr;
  }
}

function highlightPlayingRows() {
  const curId = state.currentTrack?.id;
  document.querySelectorAll('[data-track-row-id]').forEach(row => {
    row.classList.toggle('is-playing', row.dataset.trackRowId === curId);
  });
}

function renderDrawer() {
  const container = document.getElementById('drawer-content');
  document.querySelectorAll('.drawer-tab').forEach(b => {
    const active = b.dataset.drawerTab === state.drawerTab;
    b.classList.toggle('is-active', active);
    b.setAttribute('aria-selected', String(active));
  });
  container.innerHTML = state.drawerTab === 'queue' ? queueHTML() : lyricsHTML();
}

function renderSheetAux() {
  document.getElementById('sheet-pane-lyrics').innerHTML = lyricsHTML();
  document.getElementById('sheet-pane-queue').innerHTML = queueHTML();
}

// =========================================================================
// Page Views
// =========================================================================

async function renderCurrentView() {
  const root = document.getElementById('main-view');
  trackListsRegistry.clear(); // Prevent unbounded memory growth across navigation
  renderSidebar();
  if (state.view === 'home') await renderHomeView(root);
  else if (state.view === 'search') renderSearchView(root);
  else if (state.view === 'library') await renderLibraryView(root);
  else if (state.view === 'playlist' && state.activePlaylistId) await renderPlaylistView(root, state.activePlaylistId);
  else if (state.view === 'windows') await renderWindowsView(root);
  else if (state.view === 'connect') await renderConnectView(root);
}

async function renderHomeView(root) {
  root.innerHTML = `<div class="state-box"><p>Memuat Discover lokal...</p></div>`;
  try {
    const q = new URLSearchParams({ sort: state.homeSort, year: state.homeYear });
    state.homeData = await api(`/api/home?${q.toString()}`);
    state.playlists = state.homeData.playlists || [];
    state.availableYears = state.homeData.availableYears || [];
    renderSidebar();
  } catch (err) {
    root.innerHTML = `<div class="alert-box is-error">Gagal memuat Discover: ${esc(err.message)}</div>`;
    return;
  }

  const { moods = [], playlists = [], trending = [], recent = [], featured = [], stats } = state.homeData;
  trackListsRegistry.set('home-trending', trending);
  trackListsRegistry.set('home-recent', recent);
  trackListsRegistry.set('home-featured', featured);

  root.innerHTML = `
    <div class="page-header">
      <div>
        <h1 class="page-title">Discover</h1>
        <p class="page-subtitle">Database cloud PostgreSQL (<span class="mono">schema: music</span>) tanpa membebani disk lokal. ${stats ? `${stats.totalTracks} lagu · ${stats.totalPlaylists} playlist.` : ''}</p>
      </div>
      <div style="display:flex;gap:8px;flex-wrap:wrap">
        <button type="button" class="btn btn-primary" id="btn-quick-play-trending">Putar Trending</button>
        <button type="button" class="btn" id="btn-home-seed">Perbarui Katalog & Tahun</button>
      </div>
    </div>

    <section class="section">
      <div class="section-head"><h2 class="section-title">Mood & Tangga Lagu</h2></div>
      <div class="chip-row">
        ${moods.map(m => `
          <button type="button" class="chip ${m.id === state.activeMoodId ? 'is-active' : ''}" data-open-mood="${esc(m.id)}">
            ${esc(m.label)}
          </button>
        `).join('')}
      </div>
    </section>

    <section class="section">
      <div class="section-head">
        <h2 class="section-title">Playlist Tersimpan</h2>
        <button type="button" class="btn btn-sm" id="btn-home-import-yt">Impor Playlist YouTube</button>
      </div>
      <div class="card-grid">
        ${playlists.map(p => `
          <div class="media-card">
            <div class="media-card-art">
              <img src="${esc(p.coverProxyUrl || '/icon.svg')}" alt="${esc(p.name)}" loading="lazy" />
              <button type="button" class="media-card-play" data-play-playlist="${esc(p.id)}" aria-label="Putar ${esc(p.name)}">
                <svg viewBox="0 0 24 24" width="16" height="16" fill="currentColor"><path d="M8 5v14l11-7z"/></svg>
              </button>
            </div>
            <button type="button" style="text-align:left" data-open-playlist="${esc(p.id)}">
              <div class="media-card-title">${esc(p.name)}</div>
              <div class="media-card-sub">${p.trackCount} lagu · ${esc(p.description || 'Playlist lokal')}</div>
            </button>
          </div>
        `).join('')}
      </div>
    </section>

    ${recent.length > 0 ? `
      <section class="section">
        <div class="section-head"><h2 class="section-title">Baru Saja Diputar</h2></div>
        ${trackListHTML(recent.slice(0, 6), 'home-recent')}
      </section>
    ` : ''}

    <section class="section">
      <div class="section-head">
        <h2 class="section-title">Katalog Lagu (Urutkan Trend & Tahun)</h2>
      </div>
      ${sortToolbarHTML({ scope: 'home', sortValue: state.homeSort, yearValue: state.homeYear })}
      ${trackListHTML(featured, 'home-featured')}
    </section>
  `;
}

function renderSearchView(root) {
  const { local = [], remote = [], artists = [], albums = [], playlists = [], warning = '' } = state.searchResults;
  trackListsRegistry.set('search-local', local);
  trackListsRegistry.set('search-remote', remote);

  const tabs = [
    ['all', 'Semua'],
    ['song', 'Lagu'],
    ['artist', 'Artis'],
    ['album', 'Album'],
    ['playlist', 'Playlist'],
    ['local', 'Hanya Lokal']
  ];

  root.innerHTML = `
    <div class="page-header">
      <div>
        <h1 class="page-title">Cari Musik</h1>
        <p class="page-subtitle">Pencarian multi-kategori (Lagu, Artis, Album, Playlist, Lokal) dengan pengurutan Trend & Tahun Rilis.</p>
      </div>
    </div>

    <div class="chip-row" style="margin-bottom:14px">
      ${tabs.map(([k, lbl]) => `
        <button type="button" class="chip ${state.searchType === k ? 'is-active' : ''}" data-search-type="${k}">${lbl}</button>
      `).join('')}
    </div>

    ${state.searchQuery ? sortToolbarHTML({ scope: 'search', sortValue: state.searchSort, yearValue: state.searchYear }) : ''}

    ${!state.searchQuery && state.searchHistory.length > 0 ? `
      <section class="section">
        <div class="section-head">
          <h2 class="section-title">Pencarian Terakhir</h2>
          <button type="button" class="btn btn-sm" id="btn-clear-search-history">Hapus Riwayat</button>
        </div>
        <div class="chip-row">
          ${state.searchHistory.map(h => `
            <button type="button" class="chip" data-run-query="${esc(h)}">${esc(h)}</button>
          `).join('')}
        </div>
      </section>
    ` : ''}

    ${state.searchLoading ? `<div class="state-box"><p>Mencari "${esc(state.searchQuery)}"...</p></div>` : ''}

    ${!state.searchLoading && !state.searchQuery ? `
      <div class="state-box">
        <h3>Ketik di kotak pencarian atas</h3>
        <p>Cari judul lagu, nama artis, album, tahun (contoh: "City Pop 1980s", "Indie Indonesia 2024"), atau tempel link playlist YouTube.</p>
      </div>
    ` : ''}

    ${!state.searchLoading && state.searchQuery ? `
      ${warning ? `<div class="alert-box">${esc(warning)}</div>` : ''}

      ${local.length > 0 ? `
        <section class="section">
          <div class="section-head"><h2 class="section-title">Cocok di Pustaka Lokal (${local.length})</h2></div>
          ${trackListHTML(local, 'search-local')}
        </section>
      ` : ''}

      ${(state.searchType === 'all' || state.searchType === 'song') && remote.length > 0 ? `
        <section class="section">
          <div class="section-head"><h2 class="section-title">Lagu (${remote.length})</h2></div>
          ${trackListHTML(remote, 'search-remote')}
        </section>
      ` : ''}

      ${(state.searchType === 'all' || state.searchType === 'artist') && artists.length > 0 ? `
        <section class="section">
          <div class="section-head"><h2 class="section-title">Artis</h2></div>
          <div class="card-grid">
            ${artists.map(a => `
              <button type="button" class="media-card" data-run-query="${esc(a.name)}">
                <div class="media-card-art is-round">
                  <img src="${esc(a.thumbProxyUrl || '/icon.svg')}" alt="${esc(a.name)}" loading="lazy" />
                </div>
                <div class="media-card-title">${esc(a.name)}</div>
                <div class="media-card-sub">${esc(a.subscribers || 'Artis')}</div>
              </button>
            `).join('')}
          </div>
        </section>
      ` : ''}

      ${(state.searchType === 'all' || state.searchType === 'album') && albums.length > 0 ? `
        <section class="section">
          <div class="section-head"><h2 class="section-title">Album</h2></div>
          <div class="card-grid">
            ${albums.map(al => `
              <button type="button" class="media-card" data-run-query="${esc(`${al.title} ${al.artist}`)}">
                <div class="media-card-art">
                  <img src="${esc(al.thumbProxyUrl || '/icon.svg')}" alt="${esc(al.title)}" loading="lazy" />
                </div>
                <div class="media-card-title">${esc(al.title)}</div>
                <div class="media-card-sub">${al.year ? `${al.year} · ` : ''}${esc(al.artist)}</div>
              </button>
            `).join('')}
          </div>
        </section>
      ` : ''}

      ${(state.searchType === 'all' || state.searchType === 'playlist') && playlists.length > 0 ? `
        <section class="section">
          <div class="section-head"><h2 class="section-title">Playlist YouTube (Klik untuk Impor Lokal)</h2></div>
          <div class="card-grid">
            ${playlists.map(pl => `
              <button type="button" class="media-card" data-quick-import-pl="${esc(pl.url)}">
                <div class="media-card-art">
                  <img src="${esc(pl.thumbProxyUrl || '/icon.svg')}" alt="${esc(pl.title)}" loading="lazy" />
                </div>
                <div class="media-card-title">${esc(pl.title)}</div>
                <div class="media-card-sub">${esc(pl.author || 'Playlist YouTube')}</div>
              </button>
            `).join('')}
          </div>
        </section>
      ` : ''}
    ` : ''}
  `;
}

async function renderLibraryView(root) {
  root.innerHTML = `<div class="state-box"><p>Memuat pustaka lokal...</p></div>`;
  try {
    const q = new URLSearchParams({
      filter: state.libraryFilter,
      sort: state.librarySort,
      year: state.libraryYear
    });
    const data = await api(`/api/library?${q.toString()}`);
    const tracks = data.tracks || [];
    state.availableYears = data.availableYears || state.availableYears;
    trackListsRegistry.set('library', tracks);

    const ram = data.ramCache || {};

    root.innerHTML = `
      <div class="page-header">
        <div>
          <h1 class="page-title">Pustaka (PostgreSQL)</h1>
          <p class="page-subtitle">Semua metadata, playlist, riwayat putar, dan lirik tersimpan di Supabase PostgreSQL (<span class="mono">schema: music</span>). Nol file sampah di disk PC.</p>
        </div>
        <div style="display:flex;gap:8px;flex-wrap:wrap">
          <button type="button" class="btn" id="btn-clear-ram">Bersihkan RAM Buffer</button>
          <button type="button" class="btn" id="btn-add-folder">Pindai Folder Lokal (Read-Only)</button>
        </div>
      </div>

      <div class="panel" style="margin-bottom:16px;display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:12px">
        <div>
          <div style="font-weight:600;font-size:0.88rem">Penyimpanan Aktif: Supabase PostgreSQL (<span class="mono">schema: music</span>)</div>
          <div style="font-size:0.79rem;color:var(--muted-fg)">Disk lokal: <strong>0 MB</strong> · RAM audio ring buffer: <span class="mono">${ram.audioCount || 0} lagu (${fmtBytes(ram.audioBytes || 0)})</span> · Lirik tersimpan: ${data.stats?.cachedLyrics || 0}</div>
        </div>
      </div>

      <div class="chip-row" style="margin-bottom:12px">
        ${[
          ['all', 'Semua Lagu'],
          ['trending', 'Trending'],
          ['liked', 'Disukai'],
          ['recent', 'Terakhir Diputar'],
          ['local', 'File Disk (Read-Only)']
        ].map(([k, lbl]) => `
          <button type="button" class="chip ${state.libraryFilter === k ? 'is-active' : ''}" data-lib-filter="${k}">${lbl}</button>
        `).join('')}
      </div>

      ${sortToolbarHTML({ scope: 'library', sortValue: state.librarySort, yearValue: state.libraryYear })}
      ${trackListHTML(tracks, 'library')}
    `;
  } catch (err) {
    root.innerHTML = `<div class="alert-box is-error">Gagal memuat pustaka: ${esc(err.message)}</div>`;
  }
}

async function renderPlaylistView(root, playlistId) {
  root.innerHTML = `<div class="state-box"><p>Memuat playlist...</p></div>`;
  try {
    const q = new URLSearchParams({ sort: state.playlistSort, year: state.playlistYear });
    const pl = await api(`/api/playlists/${encodeURIComponent(playlistId)}?${q.toString()}`);
    state.availableYears = pl.availableYears || state.availableYears;
    trackListsRegistry.set(`pl:${pl.id}`, pl.tracks || []);

    root.innerHTML = `
      <div id="cache-progress-banner" class="alert-box" hidden></div>
      <div class="playlist-hero">
        <img class="playlist-hero-art" src="${esc(pl.coverProxyUrl || '/icon.svg')}" alt="${esc(pl.name)}" />
        <div class="playlist-hero-info">
          <div class="playlist-hero-kicker">${pl.isSystem ? 'CURATED PLAYLIST' : 'PLAYLIST PRIBADI'}</div>
          <h1 class="page-title">${esc(pl.name)}</h1>
          <p class="page-subtitle">${esc(pl.description || `${pl.trackCount} lagu tersimpan di database lokal.`)}</p>
          <div class="playlist-hero-actions">
            <button type="button" class="btn btn-primary" data-play-list-key="pl:${esc(pl.id)}">Putar Semua</button>
            <button type="button" class="btn" data-shuffle-list-key="pl:${esc(pl.id)}">Putar Acak</button>
            ${pl.mood ? `<button type="button" class="btn" data-refresh-mood="${esc(pl.mood)}">Segarkan Scrape</button>` : ''}
            ${!pl.isSystem ? `<button type="button" class="btn btn-danger" data-delete-playlist="${esc(pl.id)}">Hapus</button>` : ''}
          </div>
        </div>
      </div>

      ${sortToolbarHTML({ scope: 'playlist', sortValue: state.playlistSort, yearValue: state.playlistYear })}
      ${trackListHTML(pl.tracks, `pl:${pl.id}`, { showRemoveFromPlaylistId: pl.id })}
    `;
  } catch (err) {
    root.innerHTML = `<div class="alert-box is-error">Gagal memuat playlist: ${esc(err.message)}</div>`;
  }
}

async function renderWindowsView(root) {
  try {
    const data = await api('/api/windows/state');
    state.windows = { ...state.windows, ...data };
    renderWindowsHeaderPill();
  } catch {}

  const w = state.windows;
  const active = w.activeApp;
  const rules = w.rules || [];
  const openApps = w.openApps || [];
  const history = w.history || [];

  root.innerHTML = `
    <div class="page-header">
      <div>
        <h1 class="page-title">Integrasi Aplikasi Windows</h1>
        <p class="page-subtitle">Pantau aplikasi fokus Windows secara real-time untuk auto-pause, ducking volume, atau ganti playlist otomatis.</p>
      </div>
      <div style="display:flex;align-items:center;gap:10px">
        <span style="font-size:0.84rem;font-weight:600">Otomatisasi</span>
        <label class="switch">
          <input type="checkbox" id="toggle-win-integration" ${w.enabled ? 'checked' : ''} />
          <span class="switch-track"></span>
        </label>
      </div>
    </div>

    <div class="panel-grid" style="margin-bottom:18px">
      <div class="panel">
        <h2 class="panel-title">Aplikasi Fokus Saat Ini</h2>
        <p class="panel-desc">Dipantau via Win32 API (<span class="mono">GetForegroundWindow</span>). Watcher: <span class="mono">${esc(w.status)}</span>.</p>
        <div class="active-app-box">
          <span class="active-app-indicator ${active ? 'is-live' : ''}"></span>
          <div style="min-width:0;flex:1">
            <div class="mono" style="font-weight:600;font-size:0.9rem">${esc(active?.processName || 'Belum ada jendela terdeteksi')}</div>
            <div style="font-size:0.8rem;color:var(--muted-fg);white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
              ${esc(active?.windowTitle || 'Jalankan start-lokalfm.bat dari desktop Windows untuk deteksi aktif.')}
            </div>
            ${active ? `<div style="margin-top:6px;display:flex;gap:5px"><span class="micro-badge is-emerald">Kategori: ${esc(active.category)}</span></div>` : ''}
          </div>
        </div>
        <div style="margin-top:12px">
          <div style="font-size:0.76rem;font-weight:600;color:var(--muted-fg);margin-bottom:6px">Simulasi Cepat:</div>
          <div style="display:flex;flex-wrap:wrap;gap:6px">
            <button type="button" class="btn btn-sm" data-sim-app="Code.exe" data-sim-cat="coding" data-sim-title="server/index.js - Visual Studio Code">VS Code</button>
            <button type="button" class="btn btn-sm" data-sim-app="vlc.exe" data-sim-cat="media" data-sim-title="Movie.mkv - VLC media player">VLC</button>
            <button type="button" class="btn btn-sm" data-sim-app="Discord.exe" data-sim-cat="communication" data-sim-title="Voice Channel - Discord">Discord</button>
            <button type="button" class="btn btn-sm" data-sim-app="cs2.exe" data-sim-cat="gaming" data-sim-title="Counter-Strike 2">Game</button>
          </div>
        </div>
      </div>

      <div class="panel">
        <h2 class="panel-title">Tambah Aturan Baru</h2>
        <p class="panel-desc">Cocokkan proses (<span class="mono">Code.exe</span>), judul jendela, atau kategori.</p>
        <form id="form-new-rule" class="form-stack">
          <div class="form-row">
            <div class="field">
              <label for="rule-match-type">Tipe</label>
              <select id="rule-match-type">
                <option value="process">Proses (.exe)</option>
                <option value="title">Judul Jendela</option>
                <option value="category">Kategori</option>
              </select>
            </div>
            <div class="field">
              <label for="rule-match-value">Target</label>
              <input id="rule-match-value" type="text" placeholder="Code.exe / gaming" required />
            </div>
          </div>
          <div class="form-row">
            <div class="field">
              <label for="rule-action">Aksi</label>
              <select id="rule-action">
                <option value="pause">Auto-Pause</option>
                <option value="duck">Ducking Volume</option>
                <option value="switch_playlist">Ganti Playlist</option>
                <option value="volume">Atur Volume</option>
              </select>
            </div>
            <div class="field">
              <label for="rule-volume">Volume (%)</label>
              <input id="rule-volume" type="number" min="0" max="100" value="25" />
            </div>
          </div>
          <div class="field">
            <label for="rule-playlist">Target Playlist</label>
            <select id="rule-playlist">
              <option value="">(Opsional)</option>
              ${state.playlists.map(p => `<option value="${esc(p.id)}">${esc(p.name)}</option>`).join('')}
            </select>
          </div>
          <button type="submit" class="btn btn-primary">Simpan Aturan</button>
        </form>
      </div>
    </div>

    <section class="section">
      <div class="section-head"><h2 class="section-title">Daftar Aturan (${rules.length})</h2></div>
      <div class="rule-list">
        ${rules.map(r => `
          <div class="rule-item">
            <div class="rule-meta">
              <div class="rule-label">${esc(r.label)}</div>
              <div class="rule-detail"><span class="mono">${esc(r.matchType)} = ${esc(r.matchValue)}</span> · Aksi: <strong>${esc(r.action)}</strong>${r.action === 'duck' || r.action === 'volume' ? ` (${r.targetVolume}%)` : ''}</div>
            </div>
            <div class="rule-controls">
              <label class="switch"><input type="checkbox" data-toggle-rule="${esc(r.id)}" ${r.enabled ? 'checked' : ''} /><span class="switch-track"></span></label>
              <button type="button" class="icon-btn-sm" data-delete-rule="${esc(r.id)}" aria-label="Hapus aturan">✕</button>
            </div>
          </div>
        `).join('')}
      </div>
    </section>

    <div class="panel-grid">
      <div class="panel">
        <h2 class="panel-title">Aplikasi Terbuka (${openApps.length})</h2>
        ${openApps.length === 0 ? `<p class="panel-desc">Belum ada jendela terdeteksi.</p>` : `
          <div style="display:flex;flex-direction:column;gap:6px;max-height:220px;overflow-y:auto">
            ${openApps.map(a => `
              <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;padding:6px 8px;border:1px solid var(--border);border-radius:6px">
                <div style="min-width:0"><div class="mono" style="font-size:0.8rem;font-weight:600">${esc(a.processName)}</div><div style="font-size:0.74rem;color:var(--muted-fg);white-space:nowrap;overflow:hidden;text-overflow:ellipsis">${esc(a.windowTitle)}</div></div>
                <button type="button" class="btn btn-sm" data-prefill-proc="${esc(a.processName)}">+ Aturan</button>
              </div>
            `).join('')}
          </div>
        `}
      </div>
      <div class="panel">
        <h2 class="panel-title">Riwayat Fokus</h2>
        ${history.length === 0 ? `<p class="panel-desc">Belum ada riwayat.</p>` : `
          <div style="display:flex;flex-direction:column;gap:5px;max-height:220px;overflow-y:auto">
            ${history.map(h => `<div style="font-size:0.8rem;padding:5px 0;border-bottom:1px solid var(--border)"><strong class="mono">${esc(h.processName)}</strong> · <span style="color:var(--muted-fg)">${esc(h.windowTitle)}</span></div>`).join('')}
          </div>
        `}
      </div>
    </div>
  `;

  document.getElementById('form-new-rule')?.addEventListener('submit', async e => {
    e.preventDefault();
    try {
      await api('/api/windows/rules', {
        method: 'POST',
        body: JSON.stringify({
          matchType: document.getElementById('rule-match-type').value,
          matchValue: document.getElementById('rule-match-value').value.trim(),
          action: document.getElementById('rule-action').value,
          targetVolume: Number(document.getElementById('rule-volume').value || 25),
          targetPlaylistId: document.getElementById('rule-playlist').value
        })
      });
      toast('Aturan Windows disimpan.');
      renderWindowsView(root);
    } catch (err) { toast(err.message, true); }
  });
}

async function renderConnectView(root) {
  try { state.health = await api('/api/health'); } catch {}
  const h = state.health || {};
  const lanUrl = h.primaryLanUrl || window.location.origin;

  root.innerHTML = `
    <div class="page-header">
      <div>
        <h1 class="page-title">HP & Pemutaran Latar Belakang</h1>
        <p class="page-subtitle">Buka LokalFM di HP lewat Wi-Fi lokal. Mendukung background audio, layar kunci (Media Session), Sleep Timer, dan Remote Control PC.</p>
      </div>
    </div>

    <div class="panel" style="margin-bottom:16px">
      <div class="qr-card">
        ${h.qrDataUrl ? `<img class="qr-img" src="${h.qrDataUrl}" alt="QR Code LokalFM" />` : ''}
        <div style="flex:1;min-width:230px">
          <h2 class="panel-title">Buka di HP (Satu Wi-Fi)</h2>
          <p class="panel-desc">Pindai QR Code atau buka URL lokal ini di Chrome Android / Safari iOS:</p>
          <div class="url-copy-row">
            <code class="code-pill mono">${esc(lanUrl)}</code>
            <button type="button" class="btn btn-primary btn-sm" data-copy-text="${esc(lanUrl)}">Salin URL</button>
          </div>
          <div style="font-size:0.8rem;color:var(--muted-fg);display:flex;flex-direction:column;gap:4px">
            <div>1. Pilih <strong>Tambahkan ke Layar Utama (Install PWA)</strong> di menu browser HP.</div>
            <div>2. Putar lagu dan kunci layar HP: audio tetap berjalan dengan kontrol notifikasi & Sleep Timer.</div>
          </div>
        </div>
      </div>
    </div>

    <div class="panel-grid">
      <div class="panel">
        <h2 class="panel-title">Perangkat Terhubung (${state.devices.length})</h2>
        <div style="display:flex;flex-direction:column;gap:8px">
          <button type="button" class="rule-item" data-select-remote="">
            <div class="rule-meta" style="text-align:left">
              <div class="rule-label">Perangkat Ini (Mode Lokal)</div>
              <div class="rule-detail">Audio diputar langsung di perangkat yang kamu pegang.</div>
            </div>
            <span class="micro-badge is-emerald">${!state.remoteTargetDeviceId ? 'AKTIF' : 'PILIH'}</span>
          </button>
          ${state.devices.filter(d => d.id !== state.myDeviceId).map(d => `
            <button type="button" class="rule-item" data-select-remote="${esc(d.id)}">
              <div class="rule-meta" style="text-align:left">
                <div class="rule-label">${esc(d.name)} <span class="mono" style="font-size:0.72rem">(${esc(d.platform)})</span></div>
                <div class="rule-detail">${d.trackTitle ? `${d.isPlaying ? 'Memutar' : 'Dijeda'}: ${esc(d.trackTitle)}` : 'Siaga'}</div>
              </div>
              <span class="micro-badge is-sky">${state.remoteTargetDeviceId === d.id ? 'REMOTE' : 'KENDALIKAN'}</span>
            </button>
          `).join('')}
        </div>
      </div>

      <div class="panel">
        <h2 class="panel-title">Izin Firewall Windows</h2>
        <p class="panel-desc">Jalankan sekali di PowerShell Administrator bila HP tidak bisa membuka LAN URL:</p>
        <code class="code-pill mono" style="display:block;font-size:0.75rem;margin-bottom:10px">New-NetFirewallRule -DisplayName "LokalFM" -Direction Inbound -Protocol TCP -LocalPort ${h.port || 3456} -Action Allow</code>
        <button type="button" class="btn btn-sm" data-copy-text='New-NetFirewallRule -DisplayName "LokalFM" -Direction Inbound -Protocol TCP -LocalPort ${h.port || 3456} -Action Allow'>Salin Perintah</button>
      </div>
    </div>
  `;
}

// =========================================================================
// Search & Modals
// =========================================================================

async function runSearch(query) {
  const q = (query || '').trim();
  if (!q) return;

  if (q.includes('list=')) {
    openImportPlaylistModal(q);
    return;
  }

  hideSuggestions();
  saveSearchHistory(q);
  state.searchQuery = q;
  state.view = 'search';
  state.searchLoading = true;
  document.getElementById('global-search-input').value = q;
  document.getElementById('btn-search-clear').hidden = false;
  renderCurrentView();

  try {
    if (searchAbort) searchAbort.abort();
    searchAbort = new AbortController();
    const mode = state.searchType === 'local' ? 'local' : 'all';
    const type = state.searchType === 'local' ? 'all' : state.searchType;
    const params = new URLSearchParams({ q, mode, type, sort: state.searchSort, year: state.searchYear });
    const data = await api(`/api/search?${params.toString()}`, { signal: searchAbort.signal });
    state.searchResults = {
      local: data.local || [],
      remote: data.remote || [],
      artists: data.artists || [],
      albums: data.albums || [],
      playlists: data.playlists || [],
      warning: data.warning || ''
    };
  } catch (err) {
    if (err.name === 'AbortError') return;
    state.searchResults = { local: [], remote: [], artists: [], albums: [], playlists: [], warning: err.message };
  }
  state.searchLoading = false;
  renderCurrentView();
}

function hideSuggestions() {
  const pop = document.getElementById('search-suggest-pop');
  if (pop) pop.hidden = true;
}

async function fetchSuggestions(q) {
  const pop = document.getElementById('search-suggest-pop');
  if (!pop || q.trim().length < 2) { hideSuggestions(); return; }
  try {
    if (suggestAbort) suggestAbort.abort();
    suggestAbort = new AbortController();
    const data = await api(`/api/search/suggest?q=${encodeURIComponent(q.trim())}`, { signal: suggestAbort.signal });
    const list = data.suggestions || [];
    if (list.length === 0) { hideSuggestions(); return; }
    pop.innerHTML = list.map(s => `
      <button type="button" class="suggest-item" data-run-query="${esc(s.text)}">
        <span>${esc(s.text)}</span>
        <span class="suggest-sub">${esc(s.sub)}</span>
      </button>
    `).join('');
    pop.hidden = false;
  } catch {
    hideSuggestions();
  }
}

function openModal(html) {
  const root = document.getElementById('modal-root');
  document.getElementById('modal-card').innerHTML = html;
  root.hidden = false;
  root.querySelector('input, select, button')?.focus();
}

function closeModal() { document.getElementById('modal-root').hidden = true; }

function openNewPlaylistModal() {
  openModal(`
    <div class="modal-head"><h2 class="modal-title">Buat Playlist Baru</h2><button type="button" class="icon-btn-sm" data-close-modal="1">✕</button></div>
    <form id="modal-new-pl-form" class="form-stack">
      <div class="field"><label for="new-pl-name">Nama Playlist</label><input id="new-pl-name" type="text" placeholder="Contoh: Coding Malam" required /></div>
      <div class="field"><label for="new-pl-desc">Deskripsi</label><input id="new-pl-desc" type="text" placeholder="Opsional" /></div>
      <div class="modal-footer"><button type="button" class="btn" data-close-modal="1">Batal</button><button type="submit" class="btn btn-primary">Buat</button></div>
    </form>
  `);
  document.getElementById('modal-new-pl-form').addEventListener('submit', async e => {
    e.preventDefault();
    try {
      const pl = await api('/api/playlists', {
        method: 'POST',
        body: JSON.stringify({
          name: document.getElementById('new-pl-name').value.trim(),
          description: document.getElementById('new-pl-desc').value.trim()
        })
      });
      closeModal();
      toast(`Playlist "${pl.name}" dibuat.`);
      await refreshData();
      state.view = 'playlist';
      state.activePlaylistId = pl.id;
      renderCurrentView();
    } catch (err) { toast(err.message, true); }
  });
}

function openImportPlaylistModal(prefill = '') {
  openModal(`
    <div class="modal-head"><h2 class="modal-title">Impor Playlist YouTube</h2><button type="button" class="icon-btn-sm" data-close-modal="1">✕</button></div>
    <form id="modal-import-pl-form" class="form-stack">
      <div class="field"><label for="import-pl-url">URL / ID Playlist YouTube</label><input id="import-pl-url" type="text" value="${esc(prefill)}" placeholder="https://www.youtube.com/playlist?list=PL..." required /></div>
      <div class="modal-footer"><button type="button" class="btn" data-close-modal="1">Batal</button><button type="submit" class="btn btn-primary" id="btn-submit-import">Impor</button></div>
    </form>
  `);
  document.getElementById('modal-import-pl-form').addEventListener('submit', async e => {
    e.preventDefault();
    const btn = document.getElementById('btn-submit-import');
    btn.disabled = true; btn.textContent = 'Mengimpor...';
    try {
      const pl = await api('/api/playlists/import', { method: 'POST', body: JSON.stringify({ url: document.getElementById('import-pl-url').value.trim() }) });
      closeModal();
      toast(`Berhasil impor "${pl.name}" (${pl.trackCount} lagu).`);
      await refreshData();
      state.view = 'playlist';
      state.activePlaylistId = pl.id;
      renderCurrentView();
    } catch (err) {
      btn.disabled = false; btn.textContent = 'Impor';
      toast(err.message, true);
    }
  });
}

function openAddToPlaylistModal(trackId) {
  openModal(`
    <div class="modal-head"><h2 class="modal-title">Simpan ke Playlist</h2><button type="button" class="icon-btn-sm" data-close-modal="1">✕</button></div>
    <div style="display:flex;flex-direction:column;gap:6px;max-height:280px;overflow-y:auto">
      ${state.playlists.map(p => `
        <button type="button" class="rule-item" data-commit-add-pl="${esc(p.id)}" data-track-id="${esc(trackId)}">
          <span class="rule-label">${esc(p.name)}</span>
          <span class="mono" style="font-size:0.75rem;color:var(--muted-fg)">${p.trackCount} lagu</span>
        </button>
      `).join('')}
    </div>
  `);
}

function openAddFolderModal() {
  openModal(`
    <div class="modal-head"><h2 class="modal-title">Tambah Folder Musik Windows</h2><button type="button" class="icon-btn-sm" data-close-modal="1">✕</button></div>
    <form id="modal-folder-form" class="form-stack">
      <div class="field"><label for="folder-path-input">Path Folder</label><input id="folder-path-input" type="text" placeholder="D:\\Music" required /></div>
      <div class="modal-footer"><button type="button" class="btn" data-close-modal="1">Batal</button><button type="submit" class="btn btn-primary">Pindai</button></div>
    </form>
  `);
  document.getElementById('modal-folder-form').addEventListener('submit', async e => {
    e.preventDefault();
    try {
      const res = await api('/api/local/scan', { method: 'POST', body: JSON.stringify({ folder: document.getElementById('folder-path-input').value.trim() }) });
      closeModal();
      toast(`Selesai: ${res.count} file lokal terindeks.`);
      await refreshData();
      renderCurrentView();
    } catch (err) { toast(err.message, true); }
  });
}

async function refreshData() {
  try {
    const [home, health] = await Promise.all([
      api(`/api/home?sort=${encodeURIComponent(state.homeSort)}&year=${encodeURIComponent(state.homeYear)}`),
      api('/api/health')
    ]);
    state.homeData = home;
    state.playlists = home.playlists || [];
    state.availableYears = home.availableYears || [];
    state.health = health;
    if (health.windows) state.windows = { ...state.windows, ...health.windows };
    renderSidebar();
    renderWindowsHeaderPill();
  } catch {}
}

// =========================================================================
// Event Delegation & Interactions
// =========================================================================

function setSidebarOpen(open) {
  document.getElementById('sidebar').classList.toggle('is-open', open);
  document.getElementById('sidebar-backdrop').hidden = !open;
}
function setDrawerOpen(open) {
  state.drawerOpen = open;
  document.getElementById('app').classList.toggle('drawer-collapsed', !open);
}
function setSheetOpen(open) {
  document.getElementById('now-playing-sheet').hidden = !open;
  if (open) { renderPlayerUI(); renderSheetAux(); }
}
function toggleTheme() {
  const next = document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark';
  document.documentElement.dataset.theme = next;
  localStorage.setItem('lokalfm-theme', next);
  document.getElementById('theme-color-meta')?.setAttribute('content', next === 'dark' ? '#0a0a0a' : '#ffffff');
}
function toggleAutoplay(val = null) {
  state.autoplay = val === null ? !state.autoplay : Boolean(val);
  persistState();
  renderPlayerUI();
  renderDrawer();
  renderSheetAux();
  toast(state.autoplay ? 'Playlist Autoplay aktif.' : 'Playlist Autoplay dimatikan.');
}

// Drag-and-drop Queue Reordering
document.addEventListener('dragstart', e => {
  const row = e.target.closest('[data-drag-queue]');
  if (!row) return;
  dragQueueIndex = Number(row.dataset.dragQueue);
  row.classList.add('is-dragging');
});
document.addEventListener('dragover', e => {
  const row = e.target.closest('[data-drag-queue]');
  if (!row || dragQueueIndex === null) return;
  e.preventDefault();
  row.classList.add('is-drag-over');
});
document.addEventListener('dragleave', e => {
  e.target.closest('[data-drag-queue]')?.classList.remove('is-drag-over');
});
document.addEventListener('drop', e => {
  const row = e.target.closest('[data-drag-queue]');
  if (!row || dragQueueIndex === null) return;
  e.preventDefault();
  row.classList.remove('is-drag-over');
  const targetIdx = Number(row.dataset.dragQueue);
  moveQueueItem(dragQueueIndex, targetIdx);
  dragQueueIndex = null;
});
document.addEventListener('dragend', () => {
  dragQueueIndex = null;
  document.querySelectorAll('.is-dragging, .is-drag-over').forEach(el => el.classList.remove('is-dragging', 'is-drag-over'));
});

document.addEventListener('click', async e => {
  if (!e.target.closest('.search-box-wrap')) hideSuggestions();

  const target = e.target.closest('button, a');
  if (!target) return;

  if (target.dataset.closeModal) { closeModal(); return; }

  // Sleep timer presets
  if (target.dataset.setSleep) {
    const val = target.dataset.setSleep;
    if (val === 'end_of_track') startSleepTimer('end_of_track');
    else startSleepTimer('countdown', Number(val));
    closeModal();
    return;
  }

  // Navigation
  if (target.dataset.view) { state.view = target.dataset.view; setSidebarOpen(false); renderCurrentView(); return; }
  if (target.dataset.nav === 'home') { e.preventDefault(); state.view = 'home'; setSidebarOpen(false); renderCurrentView(); return; }
  if (target.dataset.openPlaylist) { state.view = 'playlist'; state.activePlaylistId = target.dataset.openPlaylist; setSidebarOpen(false); renderCurrentView(); return; }

  // Search helpers
  if (target.dataset.runQuery) { runSearch(target.dataset.runQuery); return; }
  if (target.dataset.searchType) {
    state.searchType = target.dataset.searchType;
    if (state.searchQuery) runSearch(state.searchQuery);
    else renderCurrentView();
    return;
  }
  if (target.id === 'btn-clear-search-history') {
    state.searchHistory = [];
    persistState();
    renderCurrentView();
    return;
  }
  if (target.dataset.quickImportPl) {
    toast('Mengimpor playlist YouTube ke lokal...');
    try {
      const pl = await api('/api/playlists/import', { method: 'POST', body: JSON.stringify({ url: target.dataset.quickImportPl }) });
      toast(`Playlist "${pl.name}" (${pl.trackCount} lagu) disimpan.`);
      await refreshData();
      state.view = 'playlist';
      state.activePlaylistId = pl.id;
      renderCurrentView();
    } catch (err) { toast(err.message, true); }
    return;
  }

  // Playlist card & mood clicks
  if (target.dataset.playPlaylist) {
    e.stopPropagation();
    try {
      const pl = await api(`/api/playlists/${encodeURIComponent(target.dataset.playPlaylist)}`);
      if (pl.tracks?.length) setQueueAndPlay(pl.tracks, 0);
      else toast('Playlist masih kosong.');
    } catch (err) { toast(err.message, true); }
    return;
  }

  if (target.dataset.openMood) {
    state.activeMoodId = target.dataset.openMood;
    toast('Memuat mood...');
    try {
      const data = await api(`/api/discover?mood=${encodeURIComponent(state.activeMoodId)}`);
      await refreshData();
      state.view = 'playlist';
      state.activePlaylistId = data.playlist.id;
      renderCurrentView();
    } catch (err) { toast(err.message, true); }
    return;
  }

  if (target.dataset.refreshMood) {
    toast('Menyegarkan scrape dari YouTube Music...');
    try {
      await api(`/api/discover?mood=${encodeURIComponent(target.dataset.refreshMood)}&refresh=1`);
      await refreshData();
      renderCurrentView();
      toast('Katalog diperbarui.');
    } catch (err) { toast(err.message, true); }
    return;
  }

  // Track actions
  if (target.dataset.playIndex !== undefined && target.dataset.listKey) {
    const list = trackListsRegistry.get(target.dataset.listKey) || [];
    setQueueAndPlay(list, Number(target.dataset.playIndex));
    return;
  }
  if (target.dataset.playListKey) {
    const list = trackListsRegistry.get(target.dataset.playListKey) || [];
    if (list.length) setQueueAndPlay(list, 0);
    return;
  }
  if (target.dataset.shuffleListKey) {
    const list = trackListsRegistry.get(target.dataset.shuffleListKey) || [];
    if (list.length) {
      state.shuffle = true;
      setQueueAndPlay(list, Math.floor(Math.random() * list.length));
    }
    return;
  }
  if (target.dataset.actionPlayNext) {
    const list = trackListsRegistry.get(target.dataset.listKey) || [];
    const track = list[Number(target.dataset.index)];
    if (track) addToQueue(track, true);
    return;
  }
  if (target.dataset.actionQueue) {
    const list = trackListsRegistry.get(target.dataset.listKey) || [];
    const track = list[Number(target.dataset.index)];
    if (track) addToQueue(track, false);
    return;
  }
  if (target.dataset.actionLike) {
    try {
      const res = await api(`/api/tracks/${encodeURIComponent(target.dataset.actionLike)}/like`, { method: 'POST' });
      if (state.currentTrack?.id === res.id) state.currentTrack.isLiked = res.isLiked;
      state.queue.forEach(t => { if (t.id === res.id) t.isLiked = res.isLiked; });
      renderPlayerUI();
      await refreshData();
      renderCurrentView();
    } catch (err) { toast(err.message, true); }
    return;
  }
  if (target.dataset.actionAddPl) { openAddToPlaylistModal(target.dataset.actionAddPl); return; }
  if (target.dataset.commitAddPl) {
    try {
      await api(`/api/playlists/${encodeURIComponent(target.dataset.commitAddPl)}/tracks`, { method: 'POST', body: JSON.stringify({ trackId: target.dataset.trackId }) });
      closeModal();
      toast('Ditambahkan ke playlist.');
      refreshData();
    } catch (err) { toast(err.message, true); }
    return;
  }
  if (target.dataset.actionRmPl) {
    try {
      await api(`/api/playlists/${encodeURIComponent(target.dataset.actionRmPl)}/tracks/${encodeURIComponent(target.dataset.trackId)}`, { method: 'DELETE' });
      await refreshData();
      renderCurrentView();
    } catch (err) { toast(err.message, true); }
    return;
  }
  if (target.dataset.actionCache) {
    const id = target.dataset.actionCache;
    toast('Mengunduh ke cache offline...');
    try {
      await api(`/api/tracks/${encodeURIComponent(id)}/cache`, { method: 'POST' });
      if (state.currentTrack?.id === id) state.currentTrack.isCached = true;
      toast('Lagu tersimpan offline.');
      await refreshData();
      renderPlayerUI();
      renderCurrentView();
    } catch (err) { toast(err.message, true); }
    return;
  }
  if (target.dataset.cachePlaylist) {
    try {
      const res = await api(`/api/playlists/${encodeURIComponent(target.dataset.cachePlaylist)}/cache-all`, { method: 'POST' });
      toast(`Mengunduh ${res.total} lagu ke disk lokal...`);
    } catch (err) { toast(err.message, true); }
    return;
  }
  if (target.dataset.deletePlaylist) {
    try {
      await api(`/api/playlists/${encodeURIComponent(target.dataset.deletePlaylist)}`, { method: 'DELETE' });
      state.view = 'home'; state.activePlaylistId = null;
      await refreshData(); renderCurrentView();
    } catch (err) { toast(err.message, true); }
    return;
  }

  // Queue controls
  if (target.dataset.jumpQueue !== undefined) { playTrackAt(Number(target.dataset.jumpQueue)); return; }
  if (target.dataset.moveQueue !== undefined) {
    const idx = Number(target.dataset.moveQueue);
    const dir = Number(target.dataset.dir);
    moveQueueItem(idx, idx + dir);
    return;
  }
  if (target.dataset.rmQueue !== undefined) {
    const idx = Number(target.dataset.rmQueue);
    const [removed] = state.queue.splice(idx, 1);
    if (removed) { state.priorityIds.delete(removed.id); state.autoIds.delete(removed.id); }
    if (idx < state.queueIndex) state.queueIndex--;
    persistState(); renderDrawer(); renderSheetAux();
    return;
  }
  if (target.dataset.clearPriority) {
    state.queue = state.queue.filter((t, i) => i <= state.queueIndex || !state.priorityIds.has(t.id));
    state.priorityIds.clear();
    persistState(); renderDrawer(); renderSheetAux();
    return;
  }
  if (target.dataset.clearQueue) {
    state.queue = state.currentTrack ? [state.currentTrack] : [];
    state.queueIndex = state.currentTrack ? 0 : -1;
    state.priorityIds.clear(); state.autoIds.clear();
    persistState(); renderDrawer(); renderSheetAux();
    return;
  }
  if (target.dataset.saveQueuePl) {
    if (state.queue.length === 0) return;
    try {
      const pl = await api('/api/playlists/from-queue', {
        method: 'POST',
        body: JSON.stringify({ trackIds: state.queue.map(t => t.id) })
      });
      toast(`Antrean disimpan sebagai playlist "${pl.name}".`);
      refreshData();
    } catch (err) { toast(err.message, true); }
    return;
  }
  if (target.dataset.seekSec !== undefined) { seekTo(Number(target.dataset.seekSec)); return; }

  // Library & Discover top buttons
  if (target.dataset.libFilter) { state.libraryFilter = target.dataset.libFilter; renderCurrentView(); return; }
  if (target.id === 'btn-scan-local') {
    toast('Memindai folder musik lokal...');
    try {
      const res = await api('/api/local/scan', { method: 'POST' });
      toast(`${res.count} file lokal terindeks.`);
      await refreshData(); renderCurrentView();
    } catch (err) { toast(err.message, true); }
    return;
  }
  if (target.id === 'btn-clear-ram') {
    await api('/api/cache/clear', { method: 'POST' });
    toast('RAM buffer dibersihkan.');
    renderCurrentView();
    return;
  }
  if (target.id === 'btn-add-folder') { openAddFolderModal(); return; }
  if (target.id === 'btn-home-import-yt') { openImportPlaylistModal(); return; }
  if (target.id === 'btn-quick-play-trending') {
    const list = state.homeData?.trending?.length ? state.homeData.trending : (state.homeData?.featured || []);
    if (list.length) setQueueAndPlay(list, 0);
    return;
  }
  if (target.id === 'btn-home-seed') {
    toast('Memperbarui Trending & melengkapi tahun rilis...');
    try {
      await api('/api/seed', { method: 'POST' });
      toast('Katalog dan data tahun diperbarui.');
      await refreshData(); renderCurrentView();
    } catch (err) { toast(err.message, true); }
    return;
  }

  // Windows & Connect
  if (target.dataset.simApp) {
    await api('/api/windows/simulate', {
      method: 'POST',
      body: JSON.stringify({
        processName: target.dataset.simApp,
        category: target.dataset.simCat,
        windowTitle: target.dataset.simTitle,
        isFullscreen: target.dataset.simCat === 'gaming'
      })
    }).catch(err => toast(err.message, true));
    return;
  }
  if (target.dataset.deleteRule) {
    await api(`/api/windows/rules/${encodeURIComponent(target.dataset.deleteRule)}`, { method: 'DELETE' });
    toast('Aturan dihapus.'); renderCurrentView();
    return;
  }
  if (target.dataset.prefillProc) {
    const inp = document.getElementById('rule-match-value');
    const sel = document.getElementById('rule-match-type');
    if (sel) sel.value = 'process';
    if (inp) { inp.value = target.dataset.prefillProc; inp.focus(); }
    return;
  }
  if (target.dataset.copyText) {
    navigator.clipboard.writeText(target.dataset.copyText).then(() => toast('Disalin ke clipboard.')).catch(() => toast('Gagal menyalin.', true));
    return;
  }
  if (target.dataset.selectRemote !== undefined) {
    state.remoteTargetDeviceId = target.dataset.selectRemote || null;
    renderPlayerUI(); renderCurrentView();
    toast(state.remoteTargetDeviceId ? 'Mode Remote aktif.' : 'Mode putar lokal aktif.');
  }
});

// Change delegation (Sort, Year filter, Toggles)
document.addEventListener('change', async e => {
  const el = e.target;

  if (el.dataset.sortScope) {
    const sc = el.dataset.sortScope;
    if (sc === 'home') { state.homeSort = el.value; renderCurrentView(); }
    else if (sc === 'library') { state.librarySort = el.value; renderCurrentView(); }
    else if (sc === 'playlist') { state.playlistSort = el.value; renderCurrentView(); }
    else if (sc === 'search') { state.searchSort = el.value; if (state.searchQuery) runSearch(state.searchQuery); }
    return;
  }

  if (el.dataset.yearScope) {
    const sc = el.dataset.yearScope;
    if (sc === 'home') { state.homeYear = el.value; renderCurrentView(); }
    else if (sc === 'library') { state.libraryYear = el.value; renderCurrentView(); }
    else if (sc === 'playlist') { state.playlistYear = el.value; renderCurrentView(); }
    else if (sc === 'search') { state.searchYear = el.value; if (state.searchQuery) runSearch(state.searchQuery); }
    return;
  }

  if (el.dataset.toggleAutoplay) { toggleAutoplay(el.checked); return; }

  if (el.id === 'toggle-auto-cache') {
    await api('/api/settings', { method: 'POST', body: JSON.stringify({ autoCacheOnPlay: el.checked }) });
    await refreshData();
    toast(el.checked ? 'Auto-cache aktif.' : 'Auto-cache nonaktif.');
  } else if (el.id === 'toggle-win-integration') {
    await api('/api/settings', { method: 'POST', body: JSON.stringify({ windowsIntegrationEnabled: el.checked }) });
    toast(el.checked ? 'Otomatisasi Windows aktif.' : 'Otomatisasi Windows nonaktif.');
  } else if (el.dataset.toggleRule) {
    await api(`/api/windows/rules/${encodeURIComponent(el.dataset.toggleRule)}`, { method: 'PATCH', body: JSON.stringify({ enabled: el.checked }) });
    toast(el.checked ? 'Aturan diaktifkan.' : 'Aturan dinonaktifkan.');
  }
});

// Search input live autocomplete & clear
const searchInput = document.getElementById('global-search-input');
const searchClearBtn = document.getElementById('btn-search-clear');

searchInput.addEventListener('input', () => {
  const val = searchInput.value;
  searchClearBtn.hidden = !val;
  clearTimeout(suggestTimer);
  if (val.trim().length < 2) { hideSuggestions(); return; }
  suggestTimer = setTimeout(() => fetchSuggestions(val), 240);
});

searchClearBtn.addEventListener('click', () => {
  searchInput.value = '';
  searchClearBtn.hidden = true;
  state.searchQuery = '';
  hideSuggestions();
  searchInput.focus();
  if (state.view === 'search') renderCurrentView();
});

document.getElementById('global-search-form').addEventListener('submit', e => {
  e.preventDefault();
  runSearch(searchInput.value);
});

// Static controls
document.getElementById('btn-theme-toggle').addEventListener('click', toggleTheme);
document.getElementById('btn-open-sidebar').addEventListener('click', () => setSidebarOpen(true));
document.getElementById('btn-close-sidebar').addEventListener('click', () => setSidebarOpen(false));
document.getElementById('sidebar-backdrop').addEventListener('click', () => setSidebarOpen(false));
document.getElementById('btn-toggle-drawer').addEventListener('click', () => setDrawerOpen(!state.drawerOpen));
document.getElementById('btn-close-drawer').addEventListener('click', () => setDrawerOpen(false));
document.getElementById('btn-win-pill').addEventListener('click', () => { state.view = 'windows'; renderCurrentView(); });
document.getElementById('btn-sleep-pill').addEventListener('click', openSleepTimerModal);
document.getElementById('btn-sleep-timer').addEventListener('click', openSleepTimerModal);
document.getElementById('btn-sheet-sleep').addEventListener('click', openSleepTimerModal);
document.getElementById('btn-sheet-sleep-label').addEventListener('click', openSleepTimerModal);
document.getElementById('btn-autoplay').addEventListener('click', () => toggleAutoplay());
document.getElementById('btn-sheet-autoplay').addEventListener('click', () => toggleAutoplay());
document.getElementById('btn-open-new-playlist').addEventListener('click', openNewPlaylistModal);
document.getElementById('btn-open-import').addEventListener('click', () => openImportPlaylistModal());

document.querySelectorAll('.drawer-tab').forEach(btn => {
  btn.addEventListener('click', () => { state.drawerTab = btn.dataset.drawerTab; renderDrawer(); });
});

document.getElementById('btn-expand-player').addEventListener('click', () => setSheetOpen(true));
document.getElementById('btn-close-sheet').addEventListener('click', () => setSheetOpen(false));
document.getElementById('player-track-area').addEventListener('click', e => { if (!e.target.closest('button')) setSheetOpen(true); });
document.getElementById('player-track-area').addEventListener('keydown', e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); setSheetOpen(true); } });

document.querySelectorAll('.sheet-tab').forEach(btn => {
  btn.addEventListener('click', () => {
    state.sheetTab = btn.dataset.sheetTab;
    document.querySelectorAll('.sheet-tab').forEach(b => b.classList.toggle('is-active', b === btn));
    document.getElementById('sheet-pane-player').hidden = state.sheetTab !== 'player';
    document.getElementById('sheet-pane-lyrics').hidden = state.sheetTab !== 'lyrics';
    document.getElementById('sheet-pane-queue').hidden = state.sheetTab !== 'queue';
    renderSheetAux();
  });
});

// Transport
document.getElementById('btn-play-pause').addEventListener('click', () => togglePlayPause());
document.getElementById('btn-sheet-play').addEventListener('click', () => togglePlayPause());
document.getElementById('btn-prev').addEventListener('click', () => playPrevious());
document.getElementById('btn-sheet-prev').addEventListener('click', () => playPrevious());
document.getElementById('btn-next').addEventListener('click', () => playNext(false));
document.getElementById('btn-sheet-next').addEventListener('click', () => playNext(false));

const toggleShuffle = () => { state.shuffle = !state.shuffle; persistState(); renderPlayerUI(); };
const cycleRepeat = () => {
  state.repeat = state.repeat === 'off' ? 'all' : (state.repeat === 'all' ? 'one' : 'off');
  persistState(); renderPlayerUI();
};
const likeCurrent = async () => {
  if (!state.currentTrack) return;
  const res = await api(`/api/tracks/${encodeURIComponent(state.currentTrack.id)}/like`, { method: 'POST' });
  state.currentTrack.isLiked = res.isLiked;
  renderPlayerUI(); refreshData();
};
const cacheCurrent = async () => {
  if (!state.currentTrack) return;
  toast('Menyimpan lagu aktif ke cache offline...');
  try {
    await api(`/api/tracks/${encodeURIComponent(state.currentTrack.id)}/cache`, { method: 'POST' });
    state.currentTrack.isCached = true;
    renderPlayerUI(); refreshData();
    toast('Lagu tersimpan offline.');
  } catch (err) { toast(err.message, true); }
};

document.getElementById('btn-shuffle').addEventListener('click', toggleShuffle);
document.getElementById('btn-sheet-shuffle').addEventListener('click', toggleShuffle);
document.getElementById('btn-repeat').addEventListener('click', cycleRepeat);
document.getElementById('btn-sheet-repeat').addEventListener('click', cycleRepeat);
document.getElementById('btn-player-like').addEventListener('click', likeCurrent);
document.getElementById('btn-sheet-like').addEventListener('click', likeCurrent);

['seek-bar', 'sheet-seek-bar'].forEach(id => {
  document.getElementById(id).addEventListener('input', e => {
    const dur = Number.isFinite(audio.duration) && audio.duration > 0 ? audio.duration : (state.currentTrack?.durationSec || 0);
    if (dur > 0) seekTo((Number(e.target.value) / 100) * dur);
  });
});

document.getElementById('volume-bar').addEventListener('input', e => {
  state.volume = Number(e.target.value);
  state.baseVolume = state.volume;
  state.isDucked = false;
  state.isMuted = state.volume === 0;
  applyAudioVolume(); persistState();
});

document.getElementById('btn-mute').addEventListener('click', () => { state.isMuted = !state.isMuted; applyAudioVolume(); });
document.getElementById('modal-root').addEventListener('click', e => { if (e.target.id === 'modal-root') closeModal(); });

document.addEventListener('keydown', e => {
  if (e.key === 'Escape') {
    hideSuggestions();
    if (!document.getElementById('modal-root').hidden) closeModal();
    else if (!document.getElementById('now-playing-sheet').hidden) setSheetOpen(false);
    else setSidebarOpen(false);
    return;
  }
  const tag = (e.target?.tagName || '').toLowerCase();
  if (tag === 'input' || tag === 'textarea' || tag === 'select') return;

  if (e.key === '/') { e.preventDefault(); searchInput.focus(); }
  else if (e.code === 'Space') { e.preventDefault(); togglePlayPause(); }
  else if (e.key === 'ArrowRight') seekTo((audio.currentTime || 0) + 5);
  else if (e.key === 'ArrowLeft') seekTo(Math.max(0, (audio.currentTime || 0) - 5));
  else if (e.key.toLowerCase() === 'm') { state.isMuted = !state.isMuted; applyAudioVolume(); }
});

window.addEventListener('resize', () => {
  if (window.innerWidth >= 1280) {
    setSidebarOpen(false);
  }
  if (window.innerWidth < 1280 && state.drawerOpen && window.innerWidth < 720) {
    setDrawerOpen(false);
  }
});

async function boot() {
  restoreState();
  setDrawerOpen(window.innerWidth >= 1280);
  registerMediaSessionHandlers();
  renderPlayerUI();
  renderDrawer();
  connectWebSocket();

  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.register('/sw.js').catch(() => {});
  }

  await refreshData();
  await renderCurrentView();
}

boot();
