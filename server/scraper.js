import { Innertube } from 'youtubei.js';
import { spawn } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import {
  ROOT_DIR,
  pool,
  upsertTracksBatch,
  updateTrackMetadata,
  upsertPlaylist,
  addTracksToPlaylistBatch
} from './db.js';

const YT_DLP_BIN = path.join(ROOT_DIR, 'bin', process.platform === 'win32' ? 'yt-dlp.exe' : 'yt-dlp');

export const MOODS = [
  { id: 'trending', label: 'Trending Sekarang', query: 'top hits trending music', description: 'Tangga lagu populer & trending live dari YouTube Music' },
  { id: 'coding', label: 'Coding & Deep Work', query: 'synthwave lofi coding beats instrumental', description: 'Ritme stabil untuk ngoding dan fokus panjang' },
  { id: 'lofi', label: 'Lo-Fi Chill', query: 'lofi hip hop chillhop beats study', description: 'Ketukan santai ala kafe dan malam hari' },
  { id: 'focus', label: 'Ambient Focus', query: 'ambient instrumental focus music piano', description: 'Instrumen tenang tanpa vokal mengganggu' },
  { id: 'indie', label: 'Indie & City Pop', query: 'japanese city pop indie chill music', description: 'Nuansa hangat untuk sore dan berkendara' },
  { id: 'gaming', label: 'Game OST & Energy', query: 'electronic cyberpunk game soundtrack energetic', description: 'Tempo cepat untuk sesi gaming dan adrenalin' },
  { id: 'acoustic', label: 'Acoustic & Coffee', query: 'acoustic guitar indie folk coffee shop songs', description: 'Akustik ringan untuk istirahat sejenak' }
];

let ytPromise = null;

// Strict byte-capped & TTL-evicted In-Memory LRU caches (ZERO disk writes, ZERO unbounded RAM leaks!)
const MAX_AUDIO_RAM_ITEMS = 6;
const MAX_AUDIO_RAM_BYTES = 32 * 1024 * 1024; // 32 MB hard cap
const AUDIO_TTL_MS = 10 * 60 * 1000;          // 10 minutes
const MAX_SINGLE_TRACK_BYTES = 28 * 1024 * 1024;

const MAX_THUMB_RAM_ITEMS = 100;
const MAX_THUMB_RAM_BYTES = 6 * 1024 * 1024;  // 6 MB hard cap
const THUMB_TTL_MS = 15 * 60 * 1000;          // 15 minutes

const audioRamCache = new Map(); // videoId -> { buffer, mime, fetchedAt }
const inFlightAudio = new Map(); // videoId -> Promise<{ buffer, mime }>
const thumbRamCache = new Map(); // url -> { buffer, mime, fetchedAt }
let audioRamBytesTotal = 0;
let thumbRamBytesTotal = 0;

// Concurrency limiter for yt-dlp child processes (prevents spawn storms if user clicks 10 tracks fast)
const MAX_CONCURRENT_YTDLP = 2;
let activeYtdlpCount = 0;
const ytdlpWaitQueue = [];

function acquireYtdlpSlot() {
  if (activeYtdlpCount < MAX_CONCURRENT_YTDLP) {
    activeYtdlpCount++;
    return Promise.resolve();
  }
  return new Promise(resolve => ytdlpWaitQueue.push(resolve));
}

function releaseYtdlpSlot() {
  activeYtdlpCount = Math.max(0, activeYtdlpCount - 1);
  const next = ytdlpWaitQueue.shift();
  if (next) {
    activeYtdlpCount++;
    next();
  }
}

function evictExpiredCaches() {
  const now = Date.now();
  for (const [k, v] of audioRamCache.entries()) {
    if (now - v.fetchedAt > AUDIO_TTL_MS) {
      audioRamBytesTotal -= v.buffer.length;
      audioRamCache.delete(k);
    }
  }
  for (const [k, v] of thumbRamCache.entries()) {
    if (now - v.fetchedAt > THUMB_TTL_MS) {
      thumbRamBytesTotal -= v.buffer.length;
      thumbRamCache.delete(k);
    }
  }
}

// Background sweep every 60s (.unref() so it never blocks Node exit)
const sweepTimer = setInterval(evictExpiredCaches, 60_000);
sweepTimer.unref?.();

export function getRamCacheStats() {
  evictExpiredCaches();
  return {
    audioCount: audioRamCache.size,
    audioBytes: Math.max(0, audioRamBytesTotal),
    audioCapBytes: MAX_AUDIO_RAM_BYTES,
    thumbCount: thumbRamCache.size,
    thumbBytes: Math.max(0, thumbRamBytesTotal),
    activeDownloads: activeYtdlpCount
  };
}

export function clearRamCaches() {
  audioRamCache.clear();
  thumbRamCache.clear();
  audioRamBytesTotal = 0;
  thumbRamBytesTotal = 0;
}

export async function getInnertube() {
  if (!ytPromise) {
    ytPromise = Innertube.create({ retrieve_player: false }).catch(err => {
      ytPromise = null;
      throw err;
    });
  }
  return ytPromise;
}

function upgradeThumbUrl(url, videoId) {
  if (!url) return videoId ? `https://i.ytimg.com/vi/${videoId}/hqdefault.jpg` : '';
  if (url.includes('googleusercontent.com')) {
    return url.replace(/=w\d+-h\d+[^&]*/, '=w544-h544-l90-rj');
  }
  return url;
}

function parseDurationToSec(d) {
  if (!d) return 0;
  if (typeof d === 'number') return Math.round(d);
  if (typeof d === 'object' && Number.isFinite(d.seconds)) return Math.round(d.seconds);
  const text = typeof d === 'string' ? d : (d.text || '');
  const parts = text.split(':').map(Number).filter(n => !Number.isNaN(n));
  if (parts.length === 2) return parts[0] * 60 + parts[1];
  if (parts.length === 3) return parts[0] * 3600 + parts[1] * 60 + parts[2];
  return 0;
}

export function parseCompactCount(str) {
  if (!str) return 0;
  if (typeof str === 'number') return Math.round(str);
  const text = String(str).replace(/,/g, '').trim();
  const m = /(\d+(?:\.\d+)?)\s*([KMB])?\s*(?:plays?|views?|ditonton|x)?/i.exec(text);
  if (!m) return 0;
  const val = parseFloat(m[1]);
  const unit = (m[2] || '').toUpperCase();
  const mult = unit === 'B' ? 1e9 : unit === 'M' ? 1e6 : unit === 'K' ? 1e3 : 1;
  return Math.round(val * mult);
}

export function extractReleaseYear(item, extraTexts = []) {
  const nowYear = new Date().getFullYear();
  const texts = [...extraTexts];
  if (item?.year) texts.push(String(item.year));
  if (item?.published?.text) texts.push(item.published.text);
  if (item?.album?.name) texts.push(item.album.name);
  if (Array.isArray(item?.flex_columns)) {
    for (const fc of item.flex_columns) {
      if (fc?.title?.text) texts.push(fc.title.text);
    }
  }
  for (const t of texts) {
    const s = String(t || '');
    const ym = /\b(19[6-9]\d|20[0-2]\d)\b/.exec(s);
    if (ym) {
      const y = Number(ym[1]);
      if (y <= nowYear) return y;
    }
    const relY = /(\d+)\s*(?:years?|yr|y)\s+ago/i.exec(s);
    if (relY) return Math.max(1960, nowYear - Number(relY[1]));
    if (/\b(?:months?|weeks?|days?|hours?|minutes?)\s+ago\b/i.test(s)) return nowYear;
  }
  return 0;
}

function extractTrendScore(item) {
  if (!item) return 0;
  if (item.view_count?.text) {
    const c = parseCompactCount(item.view_count.text);
    if (c > 0) return c;
  }
  if (item.short_view_count?.text) {
    const c = parseCompactCount(item.short_view_count.text);
    if (c > 0) return c;
  }
  if (Array.isArray(item.flex_columns)) {
    for (const fc of item.flex_columns) {
      const txt = fc?.title?.text || '';
      if (/(?:plays?|views?|ditonton)/i.test(txt)) {
        const c = parseCompactCount(txt);
        if (c > 0) return c;
      }
    }
  }
  return 0;
}

function extractMusicItem(item, mood = '') {
  if (!item) return null;
  const videoId = item.id || item.video_id;
  if (!videoId || typeof videoId !== 'string' || videoId.length < 6) return null;

  const title = (typeof item.title === 'string' ? item.title : item.title?.text) || 'Untitled';
  let artist = 'Unknown Artist';
  if (Array.isArray(item.artists) && item.artists.length > 0) {
    artist = item.artists.map(a => a.name || a.text).filter(Boolean).join(', ');
  } else if (item.author?.name) {
    artist = item.author.name;
  } else if (item.authors?.length) {
    artist = item.authors.map(a => a.name).filter(Boolean).join(', ');
  } else if (Array.isArray(item.flex_columns) && item.flex_columns[1]?.title?.text) {
    const part = item.flex_columns[1].title.text.split('•')[0]?.trim();
    if (part) artist = part;
  }

  const album = item.album?.name || '';
  const durationSec = parseDurationToSec(item.duration || item.length);
  const thumbs = item.thumbnails || item.thumbnail?.contents || item.thumbnail || [];
  const bestThumb = Array.isArray(thumbs) && thumbs.length > 0
    ? thumbs[thumbs.length - 1]?.url
    : (typeof thumbs === 'string' ? thumbs : '');

  return {
    id: `yt:${videoId}`,
    source: 'youtube',
    videoId,
    title: title.trim(),
    artist: artist.trim() || 'Unknown Artist',
    album: album.trim(),
    durationSec,
    thumbnailUrl: upgradeThumbUrl(bestThumb, videoId),
    mood,
    releaseYear: extractReleaseYear(item, [title]),
    trendScore: extractTrendScore(item)
  };
}

export async function enrichTrackYear(track) {
  if (!track || (track.releaseYear && track.releaseYear >= 1950)) return track;
  try {
    const cleanTitle = (track.title || '').replace(/\([^)]*\)|\[[^\]]*\]/g, '').trim();
    const cleanArtist = (track.artist || '').split(',')[0].replace(/\s*-\s*Topic$/i, '').trim();
    const q = `${cleanTitle} ${cleanArtist}`.trim();
    if (q.length < 3) return track;

    const res = await fetch(`https://itunes.apple.com/search?term=${encodeURIComponent(q)}&entity=song&limit=2`, {
      signal: AbortSignal.timeout(4000)
    });
    if (res.ok) {
      const data = await res.json();
      const hit = data.results?.[0];
      if (hit?.releaseDate) {
        const y = new Date(hit.releaseDate).getFullYear();
        if (y >= 1950 && y <= new Date().getFullYear()) {
          await updateTrackMetadata(track.id, { releaseYear: y, album: hit.collectionName || '' });
          return { ...track, releaseYear: y, album: track.album || hit.collectionName || '' };
        }
      }
    }
  } catch {}
  return track;
}

export async function scrapeTrendingTracks(limit = 20) {
  const yt = await getInnertube();
  const rawList = [];
  const seen = new Set();

  try {
    const explore = await yt.music.getExplore();
    const trendingSection = explore.sections?.find(s => /trending/i.test(s.header?.title?.text || ''));
    const items = trendingSection?.contents || [];
    const curYear = new Date().getFullYear();

    for (let i = 0; i < items.length; i++) {
      const parsed = extractMusicItem(items[i], 'trending');
      if (parsed && !seen.has(parsed.videoId)) {
        seen.add(parsed.videoId);
        if (!parsed.trendScore) parsed.trendScore = (items.length - i) * 500_000;
        if (!parsed.releaseYear) parsed.releaseYear = curYear;
        rawList.push(parsed);
        if (rawList.length >= limit) break;
      }
    }
  } catch (err) {
    console.warn('[scraper] yt.music.getExplore trending failed:', err.message);
  }

  let tracks = await upsertTracksBatch(rawList);
  if (tracks.length < 8) {
    const fallback = await searchTracks('top trending music hits 2025 2026', { limit, mood: 'trending' });
    const existing = new Set(tracks.map(t => t.id));
    tracks = [...tracks, ...fallback.filter(t => !existing.has(t.id))];
  }

  if (tracks.length > 0) {
    await upsertPlaylist({
      id: 'mood-trending',
      name: 'Trending Sekarang',
      description: 'Tangga lagu populer & trending live dari YouTube Music',
      mood: 'trending',
      coverUrl: tracks[0]?.thumbnailUrl || '',
      isSystem: true
    });
    await addTracksToPlaylistBatch('mood-trending', tracks.map(t => t.id));
  }

  return tracks;
}

export async function searchTracks(query, { limit = 20, mood = '' } = {}) {
  const clean = (query || '').trim();
  if (!clean) return [];

  const yt = await getInnertube();
  const rawList = [];
  const seen = new Set();

  try {
    const res = await yt.music.search(clean, { type: 'song' });
    for (const shelf of (res.contents || [])) {
      for (const item of (shelf.contents || [])) {
        const parsed = extractMusicItem(item, mood);
        if (parsed && !seen.has(parsed.videoId)) {
          seen.add(parsed.videoId);
          rawList.push(parsed);
          if (rawList.length >= limit) break;
        }
      }
      if (rawList.length >= limit) break;
    }
  } catch (err) {
    console.warn('[scraper] yt.music.search fallback:', err.message);
  }

  if (rawList.length < Math.min(8, limit)) {
    try {
      const res2 = await yt.search(clean, { type: 'video' });
      for (const v of (res2.videos || [])) {
        const parsed = extractMusicItem(v, mood);
        if (parsed && parsed.durationSec > 30 && parsed.durationSec < 14400 && !seen.has(parsed.videoId)) {
          seen.add(parsed.videoId);
          rawList.push(parsed);
          if (rawList.length >= limit) break;
        }
      }
    } catch {}
  }

  // Single batched Postgres write instead of 20 sequential queries!
  const tracks = await upsertTracksBatch(rawList);
  Promise.all(tracks.slice(0, 5).map(t => enrichTrackYear(t))).catch(() => {});
  return tracks;
}

export async function searchAdvanced(query, { type = 'all', limit = 20 } = {}) {
  const clean = (query || '').trim();
  if (!clean) return { tracks: [], artists: [], albums: [], playlists: [] };

  const yt = await getInnertube();
  const tasks = {
    tracks: (type === 'all' || type === 'song') ? searchTracks(clean, { limit }) : Promise.resolve([]),
    artists: (type === 'all' || type === 'artist')
      ? yt.music.search(clean, { type: 'artist' }).then(r =>
          (r.contents?.flatMap(s => s.contents || []) || []).slice(0, 8).map(a => {
            const thumbs = a.thumbnails || a.thumbnail?.contents || [];
            const thumb = thumbs[thumbs.length - 1]?.url || '';
            return {
              id: a.id || a.browse_id || '',
              name: a.name || a.title?.text || a.flex_columns?.[0]?.title?.text || '',
              subscribers: a.subscribers || a.flex_columns?.[1]?.title?.text || '',
              thumbProxyUrl: thumb ? `/api/thumb?u=${encodeURIComponent(upgradeThumbUrl(thumb))}` : ''
            };
          }).filter(a => a.name)
        ).catch(() => [])
      : Promise.resolve([]),
    albums: (type === 'all' || type === 'album')
      ? yt.music.search(clean, { type: 'album' }).then(r =>
          (r.contents?.flatMap(s => s.contents || []) || []).slice(0, 8).map(a => {
            const thumbs = a.thumbnails || a.thumbnail?.contents || [];
            const thumb = thumbs[thumbs.length - 1]?.url || '';
            return {
              id: a.id || a.browse_id || '',
              title: a.title || a.flex_columns?.[0]?.title?.text || '',
              artist: a.author?.name || a.artists?.map(x => x.name).join(', ') || a.flex_columns?.[1]?.title?.text || '',
              year: extractReleaseYear(a),
              thumbProxyUrl: thumb ? `/api/thumb?u=${encodeURIComponent(upgradeThumbUrl(thumb))}` : ''
            };
          }).filter(a => a.title)
        ).catch(() => [])
      : Promise.resolve([]),
    playlists: (type === 'all' || type === 'playlist')
      ? yt.music.search(clean, { type: 'playlist' }).then(r =>
          (r.contents?.flatMap(s => s.contents || []) || []).slice(0, 8).map(p => {
            const thumbs = p.thumbnails || p.thumbnail?.contents || [];
            const thumb = thumbs[thumbs.length - 1]?.url || '';
            const plId = p.id || '';
            return {
              id: plId,
              title: p.title || p.flex_columns?.[0]?.title?.text || '',
              author: p.author?.name || p.flex_columns?.[1]?.title?.text || '',
              url: plId ? `https://www.youtube.com/playlist?list=${plId}` : '',
              thumbProxyUrl: thumb ? `/api/thumb?u=${encodeURIComponent(upgradeThumbUrl(thumb))}` : ''
            };
          }).filter(p => p.title && p.id)
        ).catch(() => [])
      : Promise.resolve([])
  };

  // Run all search categories in parallel instead of sequentially (3x faster!)
  const [tracks, artists, albums, playlists] = await Promise.all([
    tasks.tracks, tasks.artists, tasks.albums, tasks.playlists
  ]);
  return { tracks, artists, albums, playlists };
}

export async function getSearchSuggestions(query) {
  const q = (query || '').trim();
  if (q.length < 2) return [];
  const suggestions = [];
  const seen = new Set();

  const lower = `%${q.toLowerCase()}%`;
  const [dbRes, ytRes] = await Promise.all([
    pool.query(`
      SELECT DISTINCT title, artist, trend_score, play_count FROM music.tracks
      WHERE lower(coalesce(title, '') || ' ' || coalesce(artist, '') || ' ' || coalesce(album, '')) LIKE $1
      ORDER BY trend_score DESC, play_count DESC
      LIMIT 5
    `, [lower]).catch(() => ({ rows: [] })),
    getInnertube()
      .then(yt => yt.music.getSearchSuggestions(q))
      .catch(() => [])
  ]);

  for (const r of dbRes.rows) {
    const key = `${r.title} - ${r.artist}`.toLowerCase();
    if (!seen.has(key)) {
      seen.add(key);
      suggestions.push({ text: r.title, sub: r.artist, source: 'db' });
    }
  }

  const sections = Array.isArray(ytRes) ? ytRes : (ytRes?.contents || []);
  const items = sections.flatMap(s => s?.contents || [s]);
  for (const item of items) {
    const text = item?.suggestion?.text || item?.query || (typeof item === 'string' ? item : '');
    if (text && !seen.has(text.toLowerCase())) {
      seen.add(text.toLowerCase());
      suggestions.push({ text, sub: 'YouTube Music', source: 'remote' });
      if (suggestions.length >= 10) break;
    }
  }

  return suggestions.slice(0, 10);
}

export function extractPlaylistId(urlOrId) {
  const input = (urlOrId || '').trim();
  if (!input) return '';
  if (/^(PL|RD|OLAK5uy_|UU|LL|VLPL|VLOLAK5uy_)[a-zA-Z0-9_-]{6,96}$/.test(input)) {
    return input.replace(/^VL/, '');
  }
  try {
    const u = new URL(input);
    const list = u.searchParams.get('list');
    if (list && /^[a-zA-Z0-9_-]{8,96}$/.test(list)) return list;
  } catch {}
  return '';
}

export async function importYoutubePlaylist(urlOrId) {
  const playlistId = extractPlaylistId(urlOrId);
  if (!playlistId) throw new Error('URL atau ID playlist YouTube tidak valid.');

  const yt = await getInnertube();
  let pl;
  try { pl = await yt.getPlaylist(playlistId); }
  catch { pl = await yt.music.getPlaylist(playlistId); }

  const title = pl?.info?.title || pl?.header?.title?.text || `Playlist ${playlistId.slice(0, 8)}`;
  const description = pl?.info?.description || '';
  const items = pl?.videos || pl?.items || pl?.contents || [];
  const rawList = [];
  const seen = new Set();

  for (const item of items) {
    const parsed = extractMusicItem(item);
    if (parsed && !seen.has(parsed.videoId)) {
      seen.add(parsed.videoId);
      rawList.push(parsed);
      if (rawList.length >= 100) break;
    }
  }

  // Single batched upsert for up to 100 tracks!
  const tracks = await upsertTracksBatch(rawList);
  return { playlistId, title, description, tracks };
}

export async function getRadioTracks(videoId, limit = 15) {
  const yt = await getInnertube();
  const up = await yt.music.getUpNext(videoId);
  const rawList = [];
  const seen = new Set([videoId]);
  for (const item of (up?.contents || [])) {
    const parsed = extractMusicItem(item);
    if (parsed && !seen.has(parsed.videoId)) {
      seen.add(parsed.videoId);
      rawList.push(parsed);
      if (rawList.length >= limit) break;
    }
  }
  return upsertTracksBatch(rawList);
}

function detectAudioMime(buf) {
  if (!buf || buf.length < 12) return 'audio/mp4';
  if (buf.subarray(4, 8).toString('ascii') === 'ftyp') return 'audio/mp4';
  if (buf[0] === 0x1a && buf[1] === 0x45 && buf[2] === 0xdf && buf[3] === 0xa3) return 'audio/webm';
  if (buf.subarray(0, 4).toString('ascii') === 'OggS') return 'audio/ogg';
  if (buf.subarray(0, 3).toString('ascii') === 'ID3' || (buf[0] === 0xff && (buf[1] & 0xe0) === 0xe0)) return 'audio/mpeg';
  return 'audio/mp4';
}

function putAudioRam(videoId, entry) {
  if (audioRamCache.has(videoId)) {
    audioRamBytesTotal -= audioRamCache.get(videoId).buffer.length;
    audioRamCache.delete(videoId);
  }
  audioRamCache.set(videoId, entry);
  audioRamBytesTotal += entry.buffer.length;

  // Enforce BOTH count cap AND strict byte cap (32 MB) so RAM can never leak!
  while (audioRamCache.size > MAX_AUDIO_RAM_ITEMS || (audioRamBytesTotal > MAX_AUDIO_RAM_BYTES && audioRamCache.size > 1)) {
    const oldestKey = audioRamCache.keys().next().value;
    if (oldestKey === undefined) break;
    const old = audioRamCache.get(oldestKey);
    audioRamBytesTotal -= old.buffer.length;
    audioRamCache.delete(oldestKey);
  }
}

export async function getAudioBufferInMemory(videoId, { forceRefresh = false } = {}) {
  evictExpiredCaches();
  if (!forceRefresh && audioRamCache.has(videoId)) {
    const hit = audioRamCache.get(videoId);
    audioRamCache.delete(videoId);
    audioRamCache.set(videoId, hit);
    return hit;
  }

  if (inFlightAudio.has(videoId)) {
    return inFlightAudio.get(videoId);
  }

  const job = (async () => {
    await acquireYtdlpSlot();
    try {
      return await new Promise((resolve, reject) => {
        if (!fs.existsSync(YT_DLP_BIN)) {
          return reject(new Error('bin/yt-dlp.exe tidak ditemukan'));
        }

        const args = [
          '--no-check-certificates',
          '--no-playlist',
          '--no-warnings',
          '--quiet',
          '--js-runtimes', 'node',
          '-f', 'bestaudio[ext=m4a][protocol=https]/bestaudio[ext=webm][protocol=https]/bestaudio',
          '-o', '-',
          `https://www.youtube.com/watch?v=${videoId}`
        ];

        const proc = spawn(YT_DLP_BIN, args, { windowsHide: true });
        const chunks = [];
        let totalBytes = 0;
        let stderrText = '';
        let settled = false;

        const finishErr = err => {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          chunks.length = 0;
          try { proc.kill('SIGKILL'); } catch {}
          reject(err);
        };

        const timer = setTimeout(() => {
          finishErr(new Error(`Timeout mengambil audio untuk ${videoId}`));
        }, 55_000);

        proc.stdout.on('data', chunk => {
          totalBytes += chunk.length;
          if (totalBytes <= MAX_SINGLE_TRACK_BYTES) {
            chunks.push(chunk);
          } else {
            finishErr(new Error('Ukuran audio melebihi batas RAM buffer (28 MB).'));
          }
        });

        proc.stderr.on('data', chunk => {
          if (stderrText.length < 512) stderrText += chunk.toString('utf8');
        });

        proc.on('error', finishErr);

        proc.on('close', code => {
          clearTimeout(timer);
          if (settled) return;
          settled = true;
          const buffer = Buffer.concat(chunks, totalBytes);
          chunks.length = 0;
          if (code !== 0 || buffer.length < 1024) {
            return reject(new Error(`Gagal memuat audio (${code}): ${stderrText.trim().slice(0, 140) || 'buffer kosong'}`));
          }
          const entry = { buffer, mime: detectAudioMime(buffer), fetchedAt: Date.now() };
          putAudioRam(videoId, entry);
          resolve(entry);
        });
      });
    } finally {
      releaseYtdlpSlot();
    }
  })();

  inFlightAudio.set(videoId, job);
  try {
    return await job;
  } finally {
    inFlightAudio.delete(videoId);
  }
}

export async function fetchThumbBufferInMemory(url) {
  if (!url || !url.startsWith('http')) return null;
  if (thumbRamCache.has(url)) {
    const hit = thumbRamCache.get(url);
    thumbRamCache.delete(url);
    thumbRamCache.set(url, hit);
    return hit;
  }
  const res = await fetch(url, {
    headers: { 'User-Agent': 'Mozilla/5.0' },
    signal: AbortSignal.timeout(7000)
  });
  if (!res.ok) return null;
  const buf = Buffer.from(await res.arrayBuffer());
  if (buf.length < 100 || buf.length > 2 * 1024 * 1024) return null;
  const entry = {
    buffer: buf,
    mime: res.headers.get('content-type') || 'image/jpeg',
    fetchedAt: Date.now()
  };
  thumbRamCache.set(url, entry);
  thumbRamBytesTotal += buf.length;

  while (thumbRamCache.size > MAX_THUMB_RAM_ITEMS || (thumbRamBytesTotal > MAX_THUMB_RAM_BYTES && thumbRamCache.size > 1)) {
    const oldest = thumbRamCache.keys().next().value;
    if (oldest === undefined) break;
    thumbRamBytesTotal -= thumbRamCache.get(oldest).buffer.length;
    thumbRamCache.delete(oldest);
  }
  return entry;
}

export async function fetchLyrics(track) {
  const { rows } = await pool.query('SELECT * FROM music.lyrics_cache WHERE track_id = $1', [track.id]);
  if (rows[0]) {
    return {
      syncedLrc: rows[0].synced_lrc || '',
      plainLyrics: rows[0].plain_lyrics || '',
      source: rows[0].source || 'postgres'
    };
  }

  const cleanTitle = (track.title || '')
    .replace(/\([^)]*(official|audio|video|lyric|hd|4k|remaster)[^)]*\)/gi, '')
    .replace(/\[[^\]]*(official|audio|video|lyric|hd|4k)[^\]]*\]/gi, '')
    .trim();
  const cleanArtist = (track.artist || '').split(',')[0].replace(/\s*-\s*Topic$/i, '').trim();

  let syncedLrc = '';
  let plainLyrics = '';
  let source = 'none';

  try {
    const params = new URLSearchParams({ track_name: cleanTitle, artist_name: cleanArtist });
    if (track.durationSec > 0) params.set('duration', String(Math.round(track.durationSec)));

    const exact = await fetch(`https://lrclib.net/api/get?${params.toString()}`, {
      headers: { 'User-Agent': 'LokalFM/2.0' },
      signal: AbortSignal.timeout(5000)
    });
    if (exact.ok) {
      const data = await exact.json();
      syncedLrc = data.syncedLyrics || '';
      plainLyrics = data.plainLyrics || '';
      if (syncedLrc || plainLyrics) source = 'lrclib';
    }

    if (!syncedLrc && !plainLyrics) {
      const q = `${cleanTitle} ${cleanArtist}`.trim();
      const search = await fetch(`https://lrclib.net/api/search?q=${encodeURIComponent(q)}`, {
        headers: { 'User-Agent': 'LokalFM/2.0' },
        signal: AbortSignal.timeout(5000)
      });
      if (search.ok) {
        const list = await search.json();
        if (Array.isArray(list) && list.length > 0) {
          const best = list.find(i => i.syncedLyrics) || list[0];
          syncedLrc = best.syncedLyrics || '';
          plainLyrics = best.plainLyrics || '';
          if (syncedLrc || plainLyrics) source = 'lrclib';
        }
      }
    }
  } catch (err) {
    console.warn('[lyrics] LRCLIB error:', err.message);
  }

  await pool.query(
    `INSERT INTO music.lyrics_cache (track_id, synced_lrc, plain_lyrics, source, fetched_at)
     VALUES ($1,$2,$3,$4,$5)
     ON CONFLICT (track_id) DO UPDATE SET
       synced_lrc = EXCLUDED.synced_lrc,
       plain_lyrics = EXCLUDED.plain_lyrics,
       source = EXCLUDED.source,
       fetched_at = EXCLUDED.fetched_at`,
    [track.id, syncedLrc, plainLyrics, source, Date.now()]
  );

  return { syncedLrc, plainLyrics, source };
}
