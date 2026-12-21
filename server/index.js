import 'dotenv/config';
import express from 'express';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import crypto from 'node:crypto';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';
import { WebSocketServer } from 'ws';
import QRCode from 'qrcode';

import {
  initDb,
  pool,
  formatTrack,
  getAvailableYears,
  getLibraryStats,
  getPlaylistWithTracks,
  getSetting,
  getTrackById,
  invalidateReadCaches,
  listPlaylists,
  recordTrackPlay,
  removeTrackFromPlaylist,
  searchTracksInDb,
  setSetting,
  sortAndFilterTracks,
  toggleTrackLike,
  upsertPlaylist,
  addTrackToPlaylist,
  addTracksToPlaylistBatch
} from './db.js';
import {
  MOODS,
  clearRamCaches,
  enrichTrackYear,
  fetchLyrics,
  fetchThumbBufferInMemory,
  getAudioBufferInMemory,
  getRadioTracks,
  getRamCacheStats,
  getSearchSuggestions,
  importYoutubePlaylist,
  scrapeTrendingTracks,
  searchAdvanced,
  searchTracks
} from './scraper.js';
import { getAudioMimeByPath, scanLocalFolders } from './localScanner.js';
import { WindowsBridge } from './windowsBridge.js';
import { seedCatalog } from './seed.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PUBLIC_DIR = path.resolve(__dirname, '..', 'public');
const PORT = Number(process.env.PORT || 3456);
const HOST = process.env.HOST || '0.0.0.0';

const app = express();
app.disable('x-powered-by');
app.use(express.json({ limit: '1mb' }));

// Zero-dependency native gzip response compression for JSON & text assets (70-80% smaller payloads on Wi-Fi/mobile!)
app.use((req, res, next) => {
  if (req.path.startsWith('/api/stream') || req.path.startsWith('/api/thumb')) return next();
  const accept = req.headers['accept-encoding'] || '';
  if (!accept.includes('gzip')) return next();

  const origJson = res.json.bind(res);
  res.json = body => {
    const raw = Buffer.from(JSON.stringify(body));
    if (raw.length < 1024) {
      res.setHeader('Content-Type', 'application/json; charset=utf-8');
      return res.send(raw);
    }
    zlib.gzip(raw, { level: 6 }, (err, gz) => {
      if (err) return origJson(body);
      res.setHeader('Content-Type', 'application/json; charset=utf-8');
      res.setHeader('Content-Encoding', 'gzip');
      res.setHeader('Vary', 'Accept-Encoding');
      res.setHeader('Content-Length', String(gz.length));
      res.end(gz);
    });
    return res;
  };
  next();
});

function getLanUrls(port) {
  const urls = [];
  const nets = os.networkInterfaces();
  for (const [name, addrs] of Object.entries(nets)) {
    for (const addr of (addrs || [])) {
      if (addr.family === 'IPv4' && !addr.internal) {
        urls.push({ iface: name, ip: addr.address, url: `http://${addr.address}:${port}` });
      }
    }
  }
  urls.sort((a, b) => {
    const score = ip => ip.startsWith('192.168.') ? 0 : ip.startsWith('10.') ? 1 : 2;
    return score(a.ip) - score(b.ip);
  });
  return urls;
}

// Cached QR & LAN metadata (avoids regenerating PNG QR on every /api/health call)
let cachedQr = { url: '', dataUrl: '', lan: [] };
async function getCachedNetworkInfo() {
  const lan = getLanUrls(PORT);
  const primaryLanUrl = lan[0]?.url || `http://localhost:${PORT}`;
  if (cachedQr.url !== primaryLanUrl || !cachedQr.dataUrl) {
    let dataUrl = '';
    try {
      dataUrl = await QRCode.toDataURL(primaryLanUrl, {
        margin: 1,
        width: 220,
        color: { dark: '#0a0a0a', light: '#ffffff' }
      });
    } catch {}
    cachedQr = { url: primaryLanUrl, dataUrl, lan };
  }
  return cachedQr;
}

// Short-lived in-memory home snapshot cache (invalidated immediately on mutations)
let homeCache = { key: '', data: null, expiresAt: 0 };
function invalidateHomeCache() {
  homeCache.expiresAt = 0;
  invalidateReadCaches({ stats: true, playlists: true });
}

// Health & Server Info
app.get('/api/health', async (_req, res) => {
  try {
    const [net, stats, winEnabled, localFolders] = await Promise.all([
      getCachedNetworkInfo(),
      getLibraryStats(),
      getSetting('windows_integration_enabled', true),
      getSetting('local_folders', [])
    ]);

    res.json({
      ok: true,
      name: 'LokalFM',
      port: PORT,
      localUrl: `http://localhost:${PORT}`,
      lan: net.lan,
      primaryLanUrl: net.url,
      qrDataUrl: net.dataUrl,
      stats,
      ramCache: getRamCacheStats(),
      memoryMB: Math.round(process.memoryUsage().rss / (1024 * 1024)),
      settings: {
        windowsIntegrationEnabled: Boolean(winEnabled),
        localFolders: localFolders || []
      },
      windows: winBridge.getState()
    });
  } catch (err) {
    res.status(500).json({ ok: false, error: err.message });
  }
});

// Home / Discover (optimized with composite indexes + CTE + 6s response cache)
app.get('/api/home', async (req, res) => {
  try {
    const sort = String(req.query.sort || 'trend');
    const year = String(req.query.year || 'all');
    const cacheKey = `${sort}|${year}`;

    if (homeCache.data && homeCache.key === cacheKey && homeCache.expiresAt > Date.now()) {
      return res.json(homeCache.data);
    }

    const [playlists, recentRes, trendingRes, allRes, years, stats] = await Promise.all([
      listPlaylists(),
      pool.query('SELECT * FROM music.tracks WHERE last_played_at > 0 ORDER BY last_played_at DESC LIMIT 12'),
      pool.query('SELECT * FROM music.tracks ORDER BY trend_score DESC, play_count DESC LIMIT 20'),
      pool.query('SELECT * FROM music.tracks ORDER BY trend_score DESC, release_year DESC, created_at DESC LIMIT 160'),
      getAvailableYears(),
      getLibraryStats()
    ]);

    const featured = sortAndFilterTracks(allRes.rows.map(formatTrack), { sort, year }).slice(0, 40);
    const payload = {
      moods: MOODS,
      playlists,
      trending: trendingRes.rows.map(formatTrack),
      recent: recentRes.rows.map(formatTrack),
      featured,
      availableYears: years,
      stats
    };

    homeCache = { key: cacheKey, data: payload, expiresAt: Date.now() + 6000 };
    res.json(payload);
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.get('/api/discover', async (req, res) => {
  const moodId = String(req.query.mood || 'trending').trim().toLowerCase();
  const refresh = req.query.refresh === '1';
  const mood = MOODS.find(m => m.id === moodId) || MOODS[0];
  const playlistId = `mood-${mood.id}`;

  try {
    const existing = await getPlaylistWithTracks(playlistId);
    if (!refresh && existing && existing.tracks.length > 0) {
      return res.json({ mood, playlist: existing, fromCache: true });
    }

    if (mood.id === 'trending') {
      await scrapeTrendingTracks(20);
      invalidateHomeCache();
      return res.json({ mood, playlist: await getPlaylistWithTracks('mood-trending'), fromCache: false });
    }

    const tracks = await searchTracks(mood.query, { limit: 16, mood: mood.id });
    await upsertPlaylist({
      id: playlistId,
      name: mood.label,
      description: mood.description,
      mood: mood.id,
      coverUrl: tracks[0]?.thumbnailUrl || '',
      isSystem: true
    });
    await addTracksToPlaylistBatch(playlistId, tracks.map(t => t.id));
    invalidateHomeCache();
    res.json({ mood, playlist: await getPlaylistWithTracks(playlistId), fromCache: false });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.get('/api/search/suggest', async (req, res) => {
  const q = String(req.query.q || '').trim();
  if (q.length < 2) return res.json({ suggestions: [] });
  try {
    res.json({ suggestions: await getSearchSuggestions(q) });
  } catch {
    res.json({ suggestions: [] });
  }
});

app.get('/api/search', async (req, res) => {
  const q = String(req.query.q || '').trim();
  const mode = String(req.query.mode || 'all');
  const type = String(req.query.type || 'all');
  const sort = String(req.query.sort || 'trend');
  const year = String(req.query.year || 'all');
  if (!q) return res.json({ local: [], remote: [], artists: [], albums: [], playlists: [] });

  try {
    const dbTracks = await searchTracksInDb(q, 40);
    const local = sortAndFilterTracks(dbTracks, { sort, year });

    if (mode === 'local') {
      return res.json({ local, remote: [], artists: [], albums: [], playlists: [] });
    }

    try {
      const adv = await searchAdvanced(q, { type, limit: 24 });
      const remote = sortAndFilterTracks(adv.tracks || [], { sort, year });
      invalidateHomeCache();
      res.json({
        local,
        remote,
        artists: adv.artists || [],
        albums: adv.albums || [],
        playlists: adv.playlists || []
      });
    } catch (err) {
      res.json({
        local,
        remote: [],
        artists: [],
        albums: [],
        playlists: [],
        warning: `Pencarian online gagal, menampilkan hasil database: ${err.message}`
      });
    }
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.get('/api/library', async (req, res) => {
  try {
    const filter = String(req.query.filter || 'all');
    const sort = String(req.query.sort || 'trend');
    const year = String(req.query.year || 'all');

    let query = 'SELECT * FROM music.tracks ORDER BY created_at DESC LIMIT 300';
    if (filter === 'liked') query = 'SELECT * FROM music.tracks WHERE is_liked = TRUE ORDER BY created_at DESC LIMIT 300';
    else if (filter === 'local') query = "SELECT * FROM music.tracks WHERE source = 'local' ORDER BY title ASC LIMIT 300";
    else if (filter === 'recent') query = 'SELECT * FROM music.tracks WHERE last_played_at > 0 ORDER BY last_played_at DESC LIMIT 80';
    else if (filter === 'trending') query = 'SELECT * FROM music.tracks ORDER BY trend_score DESC, play_count DESC LIMIT 120';

    const [{ rows }, years, stats] = await Promise.all([
      pool.query(query),
      getAvailableYears(),
      getLibraryStats()
    ]);

    const tracks = sortAndFilterTracks(rows.map(formatTrack), { sort, year });
    res.json({ tracks, availableYears: years, stats, ramCache: getRamCacheStats() });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/tracks/:id/like', async (req, res) => {
  try {
    const isLiked = await toggleTrackLike(req.params.id);
    if (isLiked === null) return res.status(404).json({ error: 'Lagu tidak ditemukan' });
    invalidateHomeCache();
    res.json({ id: req.params.id, isLiked });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/prefetch/:id', async (req, res) => {
  try {
    const found = await getTrackById(req.params.id);
    if (!found) return res.status(404).json({ error: 'Lagu tidak ditemukan' });
    res.json({ ok: true, queued: true });
    if (found.raw.video_id) {
      getAudioBufferInMemory(found.raw.video_id).catch(() => {});
    }
  } catch {
    res.status(500).end();
  }
});

app.post('/api/cache/clear', (_req, res) => {
  clearRamCaches();
  res.json({ ok: true, ramCache: getRamCacheStats() });
});

app.get('/api/radio/:videoId', async (req, res) => {
  try {
    res.json({ tracks: await getRadioTracks(req.params.videoId, 15) });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.get('/api/lyrics/:id', async (req, res) => {
  try {
    const found = await getTrackById(req.params.id);
    if (!found) return res.status(404).json({ error: 'Lagu tidak ditemukan' });
    res.json(await fetchLyrics(found.track));
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

function sendRangeBuffer(req, res, buffer, mime) {
  const total = buffer.length;
  const range = req.headers.range;

  res.setHeader('Accept-Ranges', 'bytes');
  res.setHeader('Content-Type', mime);
  res.setHeader('Cache-Control', 'no-store');

  if (range) {
    const m = /bytes=(\d*)-(\d*)/.exec(range);
    let start = m && m[1] ? parseInt(m[1], 10) : 0;
    let end = m && m[2] ? parseInt(m[2], 10) : total - 1;
    if (Number.isNaN(start) || start < 0) start = 0;
    if (Number.isNaN(end) || end >= total) end = total - 1;
    if (start > end) return res.status(416).setHeader('Content-Range', `bytes */${total}`).end();
    res.status(206);
    res.setHeader('Content-Range', `bytes ${start}-${end}/${total}`);
    res.setHeader('Content-Length', String(end - start + 1));
    return res.end(buffer.subarray(start, end + 1));
  }

  res.status(200);
  res.setHeader('Content-Length', String(total));
  return res.end(buffer);
}

function sendRangeFile(req, res, filePath, mime) {
  const stat = fs.statSync(filePath);
  const total = stat.size;
  const range = req.headers.range;
  res.setHeader('Accept-Ranges', 'bytes');
  res.setHeader('Content-Type', mime);
  if (range) {
    const m = /bytes=(\d*)-(\d*)/.exec(range);
    let start = m && m[1] ? parseInt(m[1], 10) : 0;
    let end = m && m[2] ? parseInt(m[2], 10) : total - 1;
    if (Number.isNaN(start) || start < 0) start = 0;
    if (Number.isNaN(end) || end >= total) end = total - 1;
    if (start > end) return res.status(416).setHeader('Content-Range', `bytes */${total}`).end();
    res.status(206);
    res.setHeader('Content-Range', `bytes ${start}-${end}/${total}`);
    res.setHeader('Content-Length', String(end - start + 1));
    const stream = fs.createReadStream(filePath, { start, end });
    req.on('close', () => stream.destroy());
    return stream.pipe(res);
  }
  res.status(200);
  res.setHeader('Content-Length', String(total));
  const stream = fs.createReadStream(filePath);
  req.on('close', () => stream.destroy());
  return stream.pipe(res);
}

app.get('/api/stream/:id', async (req, res) => {
  try {
    const rawId = decodeURIComponent(req.params.id);
    let found = await getTrackById(rawId);
    if (!found && !rawId.includes(':')) found = await getTrackById(`yt:${rawId}`);
    if (!found) return res.status(404).json({ error: 'Track tidak ditemukan' });

    const { raw } = found;
    const rangeHeader = req.headers.range || '';
    if (!rangeHeader || rangeHeader.startsWith('bytes=0-')) {
      recordTrackPlay(raw.id).then(() => { homeCache.expiresAt = 0; }).catch(() => {});
    }

    if (raw.source === 'local' && raw.local_path && fs.existsSync(raw.local_path)) {
      return sendRangeFile(req, res, raw.local_path, getAudioMimeByPath(raw.local_path));
    }

    if (!raw.video_id) return res.status(404).json({ error: 'Sumber audio tidak tersedia' });

    const forceRefresh = req.query.retry === '1';
    const entry = await getAudioBufferInMemory(raw.video_id, { forceRefresh });
    return sendRangeBuffer(req, res, entry.buffer, entry.mime);
  } catch (err) {
    if (!res.headersSent) res.status(502).json({ error: err.message });
    else res.end();
  }
});

app.get('/api/thumb', async (req, res) => {
  const u = String(req.query.u || '').trim();
  if (!u || !/^https?:\/\//i.test(u)) return res.status(400).end();
  try {
    const parsed = new URL(u);
    const host = parsed.hostname.toLowerCase();
    if (host === 'localhost' || host.startsWith('127.') || host.startsWith('192.168.') || host.startsWith('10.')) {
      return res.status(403).end();
    }
    const entry = await fetchThumbBufferInMemory(u);
    if (!entry) return res.status(404).end();
    res.setHeader('Content-Type', entry.mime);
    res.setHeader('Cache-Control', 'public, max-age=86400');
    return res.end(entry.buffer);
  } catch {
    res.status(400).end();
  }
});

// Playlists CRUD + Import + Save from Queue
app.get('/api/playlists', async (_req, res) => {
  try { res.json({ playlists: await listPlaylists() }); }
  catch (err) { res.status(500).json({ error: err.message }); }
});

app.get('/api/playlists/:id', async (req, res) => {
  try {
    const sort = String(req.query.sort || 'default');
    const year = String(req.query.year || 'all');
    const [pl, years] = await Promise.all([
      getPlaylistWithTracks(req.params.id, { sort, year }),
      getAvailableYears()
    ]);
    if (!pl) return res.status(404).json({ error: 'Playlist tidak ditemukan' });
    res.json({ ...pl, availableYears: years });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/playlists', async (req, res) => {
  try {
    const name = String(req.body?.name || '').trim();
    const description = String(req.body?.description || '').trim();
    if (!name) return res.status(400).json({ error: 'Nama playlist wajib diisi' });
    const id = `pl-${crypto.randomBytes(5).toString('hex')}`;
    const pl = await upsertPlaylist({ id, name, description, isSystem: false });
    invalidateHomeCache();
    res.status(201).json(pl);
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/playlists/from-queue', async (req, res) => {
  try {
    const name = String(req.body?.name || '').trim() || `Antrean ${new Date().toLocaleDateString('id-ID')}`;
    const trackIds = Array.isArray(req.body?.trackIds) ? req.body.trackIds.filter(Boolean) : [];
    if (trackIds.length === 0) return res.status(400).json({ error: 'Antrean kosong' });
    const id = `pl-${crypto.randomBytes(5).toString('hex')}`;
    await upsertPlaylist({ id, name, description: `Disimpan dari antrean (${trackIds.length} lagu)`, isSystem: false });
    await addTracksToPlaylistBatch(id, trackIds);
    invalidateHomeCache();
    res.status(201).json(await getPlaylistWithTracks(id));
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.delete('/api/playlists/:id', async (req, res) => {
  try {
    await pool.query('DELETE FROM music.playlists WHERE id = $1', [req.params.id]);
    invalidateHomeCache();
    res.json({ ok: true });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/playlists/:id/tracks', async (req, res) => {
  try {
    const trackId = String(req.body?.trackId || '').trim();
    if (!trackId) return res.status(400).json({ error: 'trackId wajib diisi' });
    await addTrackToPlaylist(req.params.id, trackId);
    invalidateHomeCache();
    res.json(await getPlaylistWithTracks(req.params.id));
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.delete('/api/playlists/:id/tracks/:trackId', async (req, res) => {
  try {
    await removeTrackFromPlaylist(req.params.id, decodeURIComponent(req.params.trackId));
    invalidateHomeCache();
    res.json(await getPlaylistWithTracks(req.params.id));
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/playlists/import', async (req, res) => {
  const url = String(req.body?.url || '').trim();
  if (!url) return res.status(400).json({ error: 'URL playlist YouTube wajib diisi' });
  try {
    const imported = await importYoutubePlaylist(url);
    const id = `ytpl-${imported.playlistId}`;
    await upsertPlaylist({
      id,
      name: imported.title,
      description: imported.description || `Diimpor dari YouTube (${imported.tracks.length} lagu)`,
      coverUrl: imported.tracks[0]?.thumbnailUrl || '',
      sourceUrl: url,
      isSystem: false
    });
    await addTracksToPlaylistBatch(id, imported.tracks.map(t => t.id));
    invalidateHomeCache();
    res.status(201).json(await getPlaylistWithTracks(id));
  } catch (err) {
    res.status(400).json({ error: err.message });
  }
});

app.post('/api/local/scan', async (req, res) => {
  try {
    const folder = String(req.body?.folder || '').trim();
    let folders = (await getSetting('local_folders', [])) || [];
    if (folder) {
      if (!fs.existsSync(folder) || !fs.statSync(folder).isDirectory()) {
        return res.status(400).json({ error: `Folder tidak ditemukan: ${folder}` });
      }
      if (!folders.includes(folder)) {
        folders = [...folders, folder];
        await setSetting('local_folders', folders);
      }
    }
    const imported = await scanLocalFolders(folders);
    invalidateHomeCache();
    res.json({ ok: true, count: imported.length, folders, tracks: imported, stats: await getLibraryStats() });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/seed', async (_req, res) => {
  try {
    const result = await seedCatalog({ enrichYears: true });
    invalidateHomeCache();
    res.json({ ok: true, ...result });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/catalog/enrich', async (_req, res) => {
  try {
    const { rows } = await pool.query('SELECT * FROM music.tracks WHERE release_year = 0 OR trend_score = 0 LIMIT 24');
    const missing = rows.map(formatTrack);
    let updated = 0;
    for (let i = 0; i < missing.length; i += 4) {
      const results = await Promise.all(missing.slice(i, i + 4).map(t => enrichTrackYear(t)));
      updated += results.filter(r => r.releaseYear > 0 || r.trendScore > 0).length;
    }
    invalidateHomeCache();
    res.json({ ok: true, checked: missing.length, updated, availableYears: await getAvailableYears() });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/settings', async (req, res) => {
  try {
    const body = req.body || {};
    if (typeof body.windowsIntegrationEnabled === 'boolean') {
      await setSetting('windows_integration_enabled', body.windowsIntegrationEnabled);
      winBridge.setEnabled(body.windowsIntegrationEnabled);
      broadcast({ type: 'windows:state', state: winBridge.getState() });
    }
    res.json({
      ok: true,
      settings: {
        windowsIntegrationEnabled: Boolean(await getSetting('windows_integration_enabled', true)),
        localFolders: (await getSetting('local_folders', [])) || []
      }
    });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

// Windows Integration API (invalidates WindowsBridge in-memory rules cache on change)
function formatRule(r) {
  return {
    id: r.id,
    label: r.label,
    matchType: r.match_type,
    matchValue: r.match_value,
    action: r.action,
    targetPlaylistId: r.target_playlist_id || '',
    targetVolume: Number(r.target_volume || 0),
    enabled: Boolean(r.enabled),
    createdAt: Number(r.created_at || 0)
  };
}

app.get('/api/windows/state', async (_req, res) => {
  try {
    winBridge.requestRefresh();
    const { rows } = await pool.query('SELECT * FROM music.app_rules ORDER BY created_at ASC');
    res.json({ ...winBridge.getState(), rules: rows.map(formatRule) });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/windows/rules', async (req, res) => {
  try {
    const { label, matchType = 'process', matchValue, action, targetPlaylistId = '', targetVolume = 25, enabled = true } = req.body || {};
    if (!matchValue || !action) return res.status(400).json({ error: 'matchValue dan action wajib diisi' });
    const id = `rule-${crypto.randomBytes(4).toString('hex')}`;
    const cleanLabel = (label || `${action} saat ${matchValue}`).trim();
    const { rows } = await pool.query(
      `INSERT INTO music.app_rules (id, label, match_type, match_value, action, target_playlist_id, target_volume, enabled, created_at)
       VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9) RETURNING *`,
      [id, cleanLabel, matchType, String(matchValue).trim(), action, String(targetPlaylistId || ''), Math.max(0, Math.min(100, Number(targetVolume) || 0)), Boolean(enabled), Date.now()]
    );
    await winBridge.reloadRulesCache();
    res.status(201).json({ rule: formatRule(rows[0]) });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.patch('/api/windows/rules/:id', async (req, res) => {
  try {
    const { rows: cur } = await pool.query('SELECT * FROM music.app_rules WHERE id = $1', [req.params.id]);
    if (!cur[0]) return res.status(404).json({ error: 'Rule tidak ditemukan' });
    const enabled = typeof req.body?.enabled === 'boolean' ? req.body.enabled : cur[0].enabled;
    const targetVolume = req.body?.targetVolume !== undefined ? Math.max(0, Math.min(100, Number(req.body.targetVolume))) : cur[0].target_volume;
    const targetPlaylistId = req.body?.targetPlaylistId !== undefined ? String(req.body.targetPlaylistId) : cur[0].target_playlist_id;
    const { rows } = await pool.query(
      'UPDATE music.app_rules SET enabled = $2, target_volume = $3, target_playlist_id = $4 WHERE id = $1 RETURNING *',
      [req.params.id, enabled, targetVolume, targetPlaylistId]
    );
    await winBridge.reloadRulesCache();
    res.json({ rule: formatRule(rows[0]) });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.delete('/api/windows/rules/:id', async (req, res) => {
  try {
    await pool.query('DELETE FROM music.app_rules WHERE id = $1', [req.params.id]);
    await winBridge.reloadRulesCache();
    res.json({ ok: true });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

app.post('/api/windows/simulate', async (req, res) => {
  try {
    const appInfo = await winBridge.simulateActiveApp(req.body || {});
    res.json({ ok: true, activeApp: appInfo });
  } catch (err) {
    res.status(500).json({ error: err.message });
  }
});

// Static PWA Frontend with no-store on code files
app.use(express.static(PUBLIC_DIR, {
  setHeaders(res, filePath) {
    if (
      filePath.endsWith('sw.js') ||
      filePath.endsWith('manifest.json') ||
      filePath.endsWith('.html') ||
      filePath.endsWith('.css') ||
      filePath.endsWith('.js')
    ) {
      res.setHeader('Cache-Control', 'no-store, must-revalidate');
    }
  }
}));

app.use((req, res) => {
  if (req.path.startsWith('/api/')) return res.status(404).json({ error: 'Endpoint tidak ditemukan' });
  res.sendFile(path.join(PUBLIC_DIR, 'index.html'));
});

// HTTP + WebSocket Server with Heartbeat (prevents zombie mobile socket memory leaks!)
const server = http.createServer(app);
const wss = new WebSocketServer({ server, path: '/ws', maxPayload: 256 * 1024 });
const devices = new Map();

function broadcast(payload, excludeWs = null) {
  const data = JSON.stringify(payload);
  for (const client of wss.clients) {
    if (client !== excludeWs && client.readyState === 1) client.send(data);
  }
}

const winBridge = new WindowsBridge();
winBridge.on('state', state => broadcast({ type: 'windows:state', state }));
winBridge.on('rule_triggered', event => broadcast({ type: 'windows:rule_triggered', event }));
winBridge.on('rule_cleared', info => broadcast({ type: 'windows:rule_cleared', info }));

const wsHeartbeat = setInterval(() => {
  let pruned = false;
  for (const ws of wss.clients) {
    if (ws.isAlive === false) {
      devices.delete(ws);
      try { ws.terminate(); } catch {}
      pruned = true;
      continue;
    }
    ws.isAlive = false;
    try { ws.ping(); } catch {}
  }
  if (pruned) broadcast({ type: 'devices:list', devices: [...devices.values()] });
}, 30_000);
wsHeartbeat.unref?.();

wss.on('connection', ws => {
  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });

  const devId = crypto.randomBytes(4).toString('hex');
  devices.set(ws, { id: devId, name: 'Browser Device', platform: 'web', isPlaying: false, trackTitle: '', trackArtist: '', volume: 80 });

  ws.send(JSON.stringify({
    type: 'welcome',
    deviceId: devId,
    windows: winBridge.getState(),
    devices: [...devices.values()]
  }));

  ws.on('message', raw => {
    try {
      const msg = JSON.parse(raw.toString('utf8'));
      if (msg.type === 'device:hello') {
        const cur = devices.get(ws) || { id: devId };
        devices.set(ws, { ...cur, name: String(msg.name || 'Device').slice(0, 48), platform: String(msg.platform || 'web').slice(0, 24) });
        broadcast({ type: 'devices:list', devices: [...devices.values()] });
      } else if (msg.type === 'player:state') {
        const cur = devices.get(ws);
        if (cur) {
          cur.isPlaying = Boolean(msg.isPlaying);
          cur.trackTitle = String(msg.trackTitle || '');
          cur.trackArtist = String(msg.trackArtist || '');
          cur.trackId = String(msg.trackId || '');
          cur.currentTime = Number(msg.currentTime || 0);
          cur.duration = Number(msg.duration || 0);
          cur.volume = Number(msg.volume ?? cur.volume);
        }
        broadcast({ type: 'devices:list', devices: [...devices.values()] });
      } else if (msg.type === 'remote:command' && msg.targetDeviceId) {
        for (const [client, info] of devices.entries()) {
          if (info.id === msg.targetDeviceId && client.readyState === 1) {
            client.send(JSON.stringify({ type: 'remote:command', fromDeviceId: devId, command: msg.command, payload: msg.payload || {} }));
          }
        }
      }
    } catch {}
  });

  ws.on('close', () => {
    devices.delete(ws);
    broadcast({ type: 'devices:list', devices: [...devices.values()] });
  });
});

await initDb();
await winBridge.start();

server.listen(PORT, HOST, () => {
  const lan = getLanUrls(PORT);
  console.log('');
  console.log('======================================================');
  console.log('  LokalFM - Performance Optimized (Postgres: music)');
  console.log('======================================================');
  console.log(`  PC Browser : http://localhost:${PORT}`);
  for (const item of lan) {
    console.log(`  HP (LAN)   : ${item.url}  (${item.iface})`);
  }
  console.log('  Storage    : Supabase PostgreSQL (schema: music)');
  console.log('  RAM Cap    : 32 MB audio LRU + 6 MB thumb LRU');
  console.log('======================================================');
  console.log('');
});

process.on('SIGINT', () => {
  clearInterval(wsHeartbeat);
  winBridge.stop();
  clearRamCaches();
  pool.end().catch(() => {});
  server.close(() => process.exit(0));
});
