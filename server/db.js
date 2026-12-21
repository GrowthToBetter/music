import 'dotenv/config';
import pg from 'pg';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
export const ROOT_DIR = path.resolve(__dirname, '..');
export const LOCAL_MUSIC_DIR = path.join(ROOT_DIR, 'music');

function cleanPgUrl(raw) {
  if (!raw) throw new Error('DATABASE_URL / DIRECT_URL belum diatur di .env');
  const u = new URL(raw);
  u.searchParams.delete('schema');
  u.searchParams.delete('pgbouncer');
  return u.toString();
}

const directUrl = cleanPgUrl(process.env.DIRECT_URL || process.env.DATABASE_URL);
const pooledUrl = cleanPgUrl(process.env.DATABASE_URL || process.env.DIRECT_URL);

export const pool = new pg.Pool({
  connectionString: pooledUrl,
  max: 12,
  min: 1,
  idleTimeoutMillis: 30_000,
  connectionTimeoutMillis: 15_000,
  statement_timeout: 15_000,
  ssl: { rejectUnauthorized: false }
});

pool.on('error', err => {
  console.warn('[db] Pool idle error:', err.message);
});

// Lightweight write-through caches (eliminates repeated network RTTs to Supabase)
const settingsCache = new Map();
let statsCache = { data: null, expiresAt: 0 };
let yearsCache = { data: null, expiresAt: 0 };
let playlistsCache = { data: null, expiresAt: 0 };

export function invalidateReadCaches({ stats = true, playlists = false, years = false } = {}) {
  if (stats) statsCache.expiresAt = 0;
  if (playlists) playlistsCache.expiresAt = 0;
  if (years) yearsCache.expiresAt = 0;
}

export async function initDb() {
  const migPool = new pg.Pool({
    connectionString: directUrl,
    max: 2,
    connectionTimeoutMillis: 15_000,
    ssl: { rejectUnauthorized: false }
  });

  try {
    await migPool.query('CREATE SCHEMA IF NOT EXISTS music;');

    await migPool.query(`
      CREATE TABLE IF NOT EXISTS music.tracks (
        id TEXT PRIMARY KEY,
        source TEXT NOT NULL DEFAULT 'youtube',
        video_id TEXT,
        local_path TEXT,
        title TEXT NOT NULL,
        artist TEXT NOT NULL DEFAULT 'Unknown Artist',
        album TEXT DEFAULT '',
        duration_sec INTEGER DEFAULT 0,
        thumbnail_url TEXT DEFAULT '',
        mood TEXT DEFAULT '',
        release_year INTEGER DEFAULT 0,
        trend_score BIGINT DEFAULT 0,
        is_liked BOOLEAN DEFAULT FALSE,
        play_count INTEGER DEFAULT 0,
        last_played_at BIGINT DEFAULT 0,
        created_at BIGINT NOT NULL,
        stream_url TEXT DEFAULT ''
      );

      ALTER TABLE music.tracks ADD COLUMN IF NOT EXISTS stream_url TEXT DEFAULT '';

      CREATE TABLE IF NOT EXISTS music.playlists (
        id TEXT PRIMARY KEY,
        name TEXT NOT NULL,
        description TEXT DEFAULT '',
        mood TEXT DEFAULT '',
        cover_url TEXT DEFAULT '',
        source_url TEXT DEFAULT '',
        is_system BOOLEAN DEFAULT FALSE,
        created_at BIGINT NOT NULL,
        updated_at BIGINT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS music.playlist_tracks (
        playlist_id TEXT NOT NULL REFERENCES music.playlists(id) ON DELETE CASCADE,
        track_id TEXT NOT NULL REFERENCES music.tracks(id) ON DELETE CASCADE,
        position INTEGER NOT NULL DEFAULT 0,
        added_at BIGINT NOT NULL,
        PRIMARY KEY (playlist_id, track_id)
      );

      CREATE TABLE IF NOT EXISTS music.lyrics_cache (
        track_id TEXT PRIMARY KEY,
        synced_lrc TEXT DEFAULT '',
        plain_lyrics TEXT DEFAULT '',
        source TEXT DEFAULT '',
        fetched_at BIGINT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS music.app_rules (
        id TEXT PRIMARY KEY,
        label TEXT NOT NULL,
        match_type TEXT NOT NULL DEFAULT 'process',
        match_value TEXT NOT NULL,
        action TEXT NOT NULL,
        target_playlist_id TEXT DEFAULT '',
        target_volume INTEGER DEFAULT 25,
        enabled BOOLEAN DEFAULT TRUE,
        created_at BIGINT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS music.settings (
        key TEXT PRIMARY KEY,
        value JSONB NOT NULL
      );

      CREATE TABLE IF NOT EXISTS music.users (
        id TEXT PRIMARY KEY,
        username TEXT UNIQUE NOT NULL,
        display_name TEXT NOT NULL,
        password_hash TEXT NOT NULL,
        session_token TEXT DEFAULT '',
        created_at BIGINT NOT NULL
      );

      CREATE TABLE IF NOT EXISTS music.user_track_state (
        user_id TEXT NOT NULL,
        track_id TEXT NOT NULL REFERENCES music.tracks(id) ON DELETE CASCADE,
        is_liked BOOLEAN DEFAULT FALSE,
        play_count INTEGER DEFAULT 0,
        last_played_at BIGINT DEFAULT 0,
        PRIMARY KEY (user_id, track_id)
      );

      ALTER TABLE music.playlists ADD COLUMN IF NOT EXISTS owner_id TEXT DEFAULT 'default';
      CREATE INDEX IF NOT EXISTS idx_music_playlists_owner ON music.playlists(owner_id, updated_at DESC);
      CREATE INDEX IF NOT EXISTS idx_music_uts_user_liked ON music.user_track_state(user_id, last_played_at DESC) WHERE is_liked = TRUE;
      CREATE INDEX IF NOT EXISTS idx_music_uts_user_recent ON music.user_track_state(user_id, last_played_at DESC) WHERE last_played_at > 0;
    `);

    // Composite & Partial Indexes tailored to every hot query path in schema music
    await migPool.query(`
      CREATE INDEX IF NOT EXISTS idx_music_tracks_video_id ON music.tracks(video_id);
      CREATE INDEX IF NOT EXISTS idx_music_tracks_mood ON music.tracks(mood);
      CREATE INDEX IF NOT EXISTS idx_music_tracks_trend_play ON music.tracks(trend_score DESC, play_count DESC, release_year DESC);
      CREATE INDEX IF NOT EXISTS idx_music_tracks_year_trend ON music.tracks(release_year DESC, trend_score DESC);
      CREATE INDEX IF NOT EXISTS idx_music_tracks_created_desc ON music.tracks(created_at DESC);
      CREATE INDEX IF NOT EXISTS idx_music_tracks_liked_partial ON music.tracks(created_at DESC) WHERE is_liked = TRUE;
      CREATE INDEX IF NOT EXISTS idx_music_tracks_recent_partial ON music.tracks(last_played_at DESC) WHERE last_played_at > 0;
      CREATE INDEX IF NOT EXISTS idx_music_tracks_source_title ON music.tracks(source, title);

      CREATE INDEX IF NOT EXISTS idx_music_playlist_tracks_order ON music.playlist_tracks(playlist_id, position ASC, added_at ASC);
      CREATE INDEX IF NOT EXISTS idx_music_playlist_tracks_track ON music.playlist_tracks(track_id);
      CREATE INDEX IF NOT EXISTS idx_music_playlists_order ON music.playlists(is_system DESC, updated_at DESC);
      CREATE INDEX IF NOT EXISTS idx_music_app_rules_enabled_partial ON music.app_rules(created_at ASC) WHERE enabled = TRUE;
    `);

    // Enable pg_trgm in Supabase extensions schema for fast indexed ILIKE '%...%' search
    try {
      await migPool.query('CREATE EXTENSION IF NOT EXISTS pg_trgm WITH SCHEMA extensions;');
      await migPool.query(`
        CREATE INDEX IF NOT EXISTS idx_music_tracks_search_trgm
        ON music.tracks USING GIN (
          (lower(coalesce(title, '') || ' ' || coalesce(artist, '') || ' ' || coalesce(album, '')))
          extensions.gin_trgm_ops
        );
      `);
    } catch (err) {
      console.warn('[db] pg_trgm index optional skip:', err.message);
    }

    // Seed defaults
    const defaults = [
      ['windows_integration_enabled', true],
      ['autoplay_enabled', true],
      ['local_folders', []]
    ];
    for (const [k, v] of defaults) {
      await migPool.query(
        'INSERT INTO music.settings (key, value) VALUES ($1, $2::jsonb) ON CONFLICT (key) DO NOTHING',
        [k, JSON.stringify(v)]
      );
    }

    const { rows: rc } = await migPool.query('SELECT COUNT(*)::int AS c FROM music.app_rules');
    if (rc[0].c === 0) {
      const now = Date.now();
      const starterRules = [
        ['rule-vlc-pause', 'Auto-pause saat buka VLC Media Player', 'process', 'vlc.exe', 'pause', '', 0, true],
        ['rule-discord-duck', 'Kecilkan volume saat fokus ke Discord', 'process', 'Discord.exe', 'duck', '', 25, false],
        ['rule-code-focus', 'Putar mood Coding saat buka VS Code', 'process', 'Code.exe', 'switch_playlist', 'mood-coding', 65, false],
        ['rule-game-duck', 'Turunkan volume saat main game fullscreen', 'category', 'gaming', 'duck', '', 30, false]
      ];
      for (const r of starterRules) {
        await migPool.query(
          `INSERT INTO music.app_rules
            (id, label, match_type, match_value, action, target_playlist_id, target_volume, enabled, created_at)
           VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9)
           ON CONFLICT (id) DO NOTHING`,
          [...r, now]
        );
      }
    }

    // Analyze tables so Postgres planner uses the new indexes immediately
    await migPool.query(`
      ANALYZE music.tracks;
      ANALYZE music.playlists;
      ANALYZE music.playlist_tracks;
      ANALYZE music.app_rules;
    `);
  } finally {
    await migPool.end();
  }
}

export async function getSetting(key, fallback = null) {
  if (settingsCache.has(key)) return settingsCache.get(key);
  const { rows } = await pool.query('SELECT value FROM music.settings WHERE key = $1', [key]);
  const val = rows[0] ? (rows[0].value ?? fallback) : fallback;
  settingsCache.set(key, val);
  return val;
}

export async function setSetting(key, value) {
  settingsCache.set(key, value);
  await pool.query(
    `INSERT INTO music.settings (key, value) VALUES ($1, $2::jsonb)
     ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value`,
    [key, JSON.stringify(value)]
  );
}

export function formatCompactCount(n) {
  const num = Number(n || 0);
  if (!Number.isFinite(num) || num <= 0) return '';
  if (num >= 1_000_000_000) return `${(num / 1_000_000_000).toFixed(1).replace(/\.0$/, '')}B`;
  if (num >= 1_000_000) return `${(num / 1_000_000).toFixed(1).replace(/\.0$/, '')}M`;
  if (num >= 1_000) return `${(num / 1_000).toFixed(1).replace(/\.0$/, '')}K`;
  return String(Math.round(num));
}

export function formatTrack(row) {
  if (!row) return null;
  const localExists = row.source === 'local' ? Boolean(row.local_path && fs.existsSync(row.local_path)) : false;
  const trendScore = Number(row.trend_score || 0);
  return {
    id: row.id,
    source: row.source,
    videoId: row.video_id || null,
    title: row.title,
    artist: row.artist,
    album: row.album || '',
    durationSec: Number(row.duration_sec || 0),
    thumbnailUrl: row.thumbnail_url || '',
    thumbProxyUrl: row.thumbnail_url
      ? (row.thumbnail_url.startsWith('/') || row.thumbnail_url.startsWith('data:')
        ? row.thumbnail_url
        : `/api/thumb?u=${encodeURIComponent(row.thumbnail_url)}`)
      : '',
    mood: row.mood || '',
    releaseYear: Number(row.release_year || 0),
    trendScore,
    trendLabel: formatCompactCount(trendScore),
    isLiked: Boolean(row.is_liked),
    playCount: Number(row.play_count || 0),
    lastPlayedAt: Number(row.last_played_at || 0),
    isLocalFile: localExists,
    createdAt: Number(row.created_at || 0)
  };
}

function normalizeTrackInput(track, now) {
  const id = track.id || (track.videoId ? `yt:${track.videoId}` : null);
  if (!id) throw new Error('Track requires id or videoId');
  const yr = Number(track.releaseYear);
  const releaseYear = Number.isFinite(yr) && yr >= 1900 && yr <= 2100 ? Math.round(yr) : 0;
  const ts = Number(track.trendScore);
  const trendScore = Number.isFinite(ts) && ts > 0 ? Math.round(ts) : 0;
  return {
    id,
    source: track.source || 'youtube',
    videoId: track.videoId || null,
    localPath: track.localPath || null,
    title: track.title || 'Untitled',
    artist: track.artist || 'Unknown Artist',
    album: track.album || '',
    durationSec: Math.max(0, Math.round(track.durationSec || 0)),
    thumbnailUrl: track.thumbnailUrl || '',
    mood: track.mood || '',
    releaseYear,
    trendScore,
    isLiked: Boolean(track.isLiked),
    createdAt: now
  };
}

export async function upsertTrack(track) {
  const results = await upsertTracksBatch([track]);
  return results[0];
}

// Single-query batched upsert via PostgreSQL UNNEST (eliminates N+1 round-trips during search/import/seed!)
export async function upsertTracksBatch(tracks) {
  if (!Array.isArray(tracks) || tracks.length === 0) return [];
  const now = Date.now();
  const dedup = new Map();
  for (const t of tracks) {
    const norm = normalizeTrackInput(t, now);
    dedup.set(norm.id, norm);
  }
  const items = [...dedup.values()];

  const { rows } = await pool.query(
    `INSERT INTO music.tracks (
      id, source, video_id, local_path, title, artist, album, duration_sec,
      thumbnail_url, mood, release_year, trend_score, is_liked, play_count, last_played_at, created_at
    )
    SELECT
      u.id, u.source, u.video_id, u.local_path, u.title, u.artist, u.album, u.duration_sec,
      u.thumbnail_url, u.mood, u.release_year, u.trend_score, u.is_liked, 0, 0, u.created_at
    FROM UNNEST(
      $1::text[], $2::text[], $3::text[], $4::text[], $5::text[], $6::text[], $7::text[], $8::int[],
      $9::text[], $10::text[], $11::int[], $12::bigint[], $13::boolean[], $14::bigint[]
    ) AS u(
      id, source, video_id, local_path, title, artist, album, duration_sec,
      thumbnail_url, mood, release_year, trend_score, is_liked, created_at
    )
    ON CONFLICT (id) DO UPDATE SET
      title = COALESCE(NULLIF(EXCLUDED.title, ''), music.tracks.title),
      artist = COALESCE(NULLIF(EXCLUDED.artist, ''), music.tracks.artist),
      album = COALESCE(NULLIF(EXCLUDED.album, ''), music.tracks.album),
      duration_sec = CASE WHEN EXCLUDED.duration_sec > 0 THEN EXCLUDED.duration_sec ELSE music.tracks.duration_sec END,
      thumbnail_url = COALESCE(NULLIF(EXCLUDED.thumbnail_url, ''), music.tracks.thumbnail_url),
      mood = CASE WHEN EXCLUDED.mood <> '' THEN EXCLUDED.mood ELSE music.tracks.mood END,
      local_path = COALESCE(NULLIF(EXCLUDED.local_path, ''), music.tracks.local_path),
      release_year = CASE WHEN EXCLUDED.release_year > 0 THEN EXCLUDED.release_year ELSE music.tracks.release_year END,
      trend_score = GREATEST(music.tracks.trend_score, EXCLUDED.trend_score)
    RETURNING *`,
    [
      items.map(i => i.id),
      items.map(i => i.source),
      items.map(i => i.videoId),
      items.map(i => i.localPath),
      items.map(i => i.title),
      items.map(i => i.artist),
      items.map(i => i.album),
      items.map(i => i.durationSec),
      items.map(i => i.thumbnailUrl),
      items.map(i => i.mood),
      items.map(i => i.releaseYear),
      items.map(i => i.trendScore),
      items.map(i => i.isLiked),
      items.map(i => i.createdAt)
    ]
  );

  invalidateReadCaches({ stats: true, years: true });
  const byId = new Map(rows.map(r => [r.id, formatTrack(r)]));
  return items.map(i => byId.get(i.id)).filter(Boolean);
}

export async function updateTrackMetadata(trackId, { releaseYear = 0, trendScore = 0, album = '' }) {
  await pool.query(
    `UPDATE music.tracks SET
      release_year = CASE WHEN $2 > 0 THEN $2 ELSE release_year END,
      trend_score = GREATEST(trend_score, $3),
      album = CASE WHEN $4 <> '' AND (album IS NULL OR album = '') THEN $4 ELSE album END
     WHERE id = $1`,
    [trackId, Math.round(releaseYear || 0), Math.round(trendScore || 0), album || '']
  );
  if (releaseYear > 0) invalidateReadCaches({ years: true, stats: false });
}

export async function recordTrackPlay(trackId) {
  await pool.query(
    'UPDATE music.tracks SET play_count = play_count + 1, last_played_at = $2 WHERE id = $1',
    [trackId, Date.now()]
  );
}

export async function toggleTrackLike(trackId) {
  const { rows } = await pool.query(
    'UPDATE music.tracks SET is_liked = NOT is_liked WHERE id = $1 RETURNING is_liked',
    [trackId]
  );
  if (!rows[0]) return null;
  invalidateReadCaches({ stats: true });
  return Boolean(rows[0].is_liked);
}

export async function getTrackById(trackId) {
  const { rows } = await pool.query('SELECT * FROM music.tracks WHERE id = $1', [trackId]);
  return rows[0] ? { raw: rows[0], track: formatTrack(rows[0]) } : null;
}

export async function searchTracksInDb(query, limit = 40) {
  const lower = `%${query.toLowerCase()}%`;
  const { rows } = await pool.query(
    `SELECT * FROM music.tracks
     WHERE lower(coalesce(title, '') || ' ' || coalesce(artist, '') || ' ' || coalesce(album, '')) LIKE $1
     ORDER BY trend_score DESC, is_liked DESC, play_count DESC
     LIMIT $2`,
    [lower, limit]
  );
  return rows.map(formatTrack);
}

export function sortAndFilterTracks(tracks, { sort = 'default', year = 'all' } = {}) {
  let list = Array.isArray(tracks) ? [...tracks] : [];

  if (year && year !== 'all') {
    if (/^\d{4}$/.test(year)) {
      const exact = Number(year);
      list = list.filter(t => t.releaseYear === exact);
    } else if (year === '2025-2026') {
      list = list.filter(t => t.releaseYear >= 2025 && t.releaseYear <= 2026);
    } else if (year === '2020-2024') {
      list = list.filter(t => t.releaseYear >= 2020 && t.releaseYear <= 2024);
    } else if (year === '2010s') {
      list = list.filter(t => t.releaseYear >= 2010 && t.releaseYear <= 2019);
    } else if (year === '2000s') {
      list = list.filter(t => t.releaseYear >= 2000 && t.releaseYear <= 2009);
    } else if (year === 'classic') {
      list = list.filter(t => t.releaseYear > 0 && t.releaseYear < 2000);
    }
  }

  if (sort === 'trend') {
    list.sort((a, b) => (b.trendScore - a.trendScore) || (b.playCount - a.playCount) || (b.releaseYear - a.releaseYear));
  } else if (sort === 'year_desc') {
    list.sort((a, b) => ((b.releaseYear || -1) - (a.releaseYear || -1)) || (b.trendScore - a.trendScore));
  } else if (sort === 'year_asc') {
    list.sort((a, b) => ((a.releaseYear || 9999) - (b.releaseYear || 9999)) || (b.trendScore - a.trendScore));
  } else if (sort === 'plays') {
    list.sort((a, b) => (b.playCount - a.playCount) || (b.lastPlayedAt - a.lastPlayedAt));
  } else if (sort === 'title') {
    list.sort((a, b) => (a.title || '').localeCompare(b.title || '', 'id', { sensitivity: 'base' }));
  } else if (sort === 'duration') {
    list.sort((a, b) => (a.durationSec || 0) - (b.durationSec || 0));
  }

  return list;
}

export async function getAvailableYears() {
  if (yearsCache.data && yearsCache.expiresAt > Date.now()) return yearsCache.data;
  const { rows } = await pool.query('SELECT DISTINCT release_year FROM music.tracks WHERE release_year > 0 ORDER BY release_year DESC');
  const data = rows.map(r => Number(r.release_year));
  yearsCache = { data, expiresAt: Date.now() + 15_000 };
  return data;
}

export async function upsertPlaylist({ id, name, description = '', mood = '', coverUrl = '', sourceUrl = '', isSystem = false }) {
  const now = Date.now();
  await pool.query(
    `INSERT INTO music.playlists (id, name, description, mood, cover_url, source_url, is_system, created_at, updated_at)
     VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$8)
     ON CONFLICT (id) DO UPDATE SET
       name = COALESCE(NULLIF(EXCLUDED.name, ''), music.playlists.name),
       description = CASE WHEN EXCLUDED.description <> '' THEN EXCLUDED.description ELSE music.playlists.description END,
       cover_url = COALESCE(NULLIF(EXCLUDED.cover_url, ''), music.playlists.cover_url),
       updated_at = EXCLUDED.updated_at`,
    [id, name, description, mood, coverUrl, sourceUrl, Boolean(isSystem), now]
  );
  invalidateReadCaches({ stats: true, playlists: true });
  return getPlaylistWithTracks(id);
}

export async function addTrackToPlaylist(playlistId, trackId) {
  return addTracksToPlaylistBatch(playlistId, [trackId]);
}

// Single-query batched playlist insertion
export async function addTracksToPlaylistBatch(playlistId, trackIds) {
  const uniqueIds = [...new Set((trackIds || []).filter(Boolean))];
  if (uniqueIds.length === 0) return;
  const now = Date.now();
  const { rows } = await pool.query(
    'SELECT COALESCE(MAX(position), -1)::int AS m FROM music.playlist_tracks WHERE playlist_id = $1',
    [playlistId]
  );
  const startPos = (rows[0]?.m ?? -1) + 1;
  const positions = uniqueIds.map((_, i) => startPos + i);

  await pool.query(
    `INSERT INTO music.playlist_tracks (playlist_id, track_id, position, added_at)
     SELECT $1, u.track_id, u.pos, $4
     FROM UNNEST($2::text[], $3::int[]) AS u(track_id, pos)
     ON CONFLICT (playlist_id, track_id) DO NOTHING`,
    [playlistId, uniqueIds, positions, now]
  );
  await pool.query('UPDATE music.playlists SET updated_at = $2 WHERE id = $1', [playlistId, now]);
  invalidateReadCaches({ playlists: true });
}

export async function removeTrackFromPlaylist(playlistId, trackId) {
  await pool.query('DELETE FROM music.playlist_tracks WHERE playlist_id = $1 AND track_id = $2', [playlistId, trackId]);
  await pool.query('UPDATE music.playlists SET updated_at = $2 WHERE id = $1', [playlistId, Date.now()]);
  invalidateReadCaches({ playlists: true });
}

// Single-pass CTE replacing correlated per-row subqueries!
export async function listPlaylists() {
  if (playlistsCache.data && playlistsCache.expiresAt > Date.now()) return playlistsCache.data;
  const { rows } = await pool.query(`
    WITH counts AS (
      SELECT playlist_id, COUNT(*)::int AS track_count
      FROM music.playlist_tracks
      GROUP BY playlist_id
    ),
    covers AS (
      SELECT DISTINCT ON (pt.playlist_id) pt.playlist_id, t.thumbnail_url AS first_thumb
      FROM music.playlist_tracks pt
      JOIN music.tracks t ON t.id = pt.track_id
      ORDER BY pt.playlist_id, pt.position ASC, pt.added_at ASC
    )
    SELECT p.*, COALESCE(c.track_count, 0) AS track_count, cv.first_thumb
    FROM music.playlists p
    LEFT JOIN counts c ON c.playlist_id = p.id
    LEFT JOIN covers cv ON cv.playlist_id = p.id
    ORDER BY
      CASE WHEN p.id = 'mood-trending' THEN 0 ELSE 1 END ASC,
      p.is_system DESC,
      p.updated_at DESC
  `);
  const data = rows.map(r => {
    const cover = r.cover_url || r.first_thumb || '';
    return {
      id: r.id,
      name: r.name,
      description: r.description || '',
      mood: r.mood || '',
      coverUrl: cover,
      coverProxyUrl: cover ? (cover.startsWith('/') || cover.startsWith('data:') ? cover : `/api/thumb?u=${encodeURIComponent(cover)}`) : '',
      sourceUrl: r.source_url || '',
      isSystem: Boolean(r.is_system),
      trackCount: Number(r.track_count || 0),
      createdAt: Number(r.created_at || 0),
      updatedAt: Number(r.updated_at || 0)
    };
  });
  playlistsCache = { data, expiresAt: Date.now() + 10_000 };
  return data;
}

export async function getPlaylistWithTracks(playlistId, opts = {}) {
  const [{ rows: pRows }, { rows: tRows }] = await Promise.all([
    pool.query('SELECT * FROM music.playlists WHERE id = $1', [playlistId]),
    pool.query(`
      SELECT t.* FROM music.playlist_tracks pt
      JOIN music.tracks t ON t.id = pt.track_id
      WHERE pt.playlist_id = $1
      ORDER BY pt.position ASC, pt.added_at ASC
    `, [playlistId])
  ]);
  const p = pRows[0];
  if (!p) return null;

  const tracks = sortAndFilterTracks(tRows.map(formatTrack), opts);
  const cover = p.cover_url || tracks[0]?.thumbnailUrl || '';
  return {
    id: p.id,
    name: p.name,
    description: p.description || '',
    mood: p.mood || '',
    coverUrl: cover,
    coverProxyUrl: cover ? (cover.startsWith('/') || cover.startsWith('data:') ? cover : `/api/thumb?u=${encodeURIComponent(cover)}`) : '',
    sourceUrl: p.source_url || '',
    isSystem: Boolean(p.is_system),
    trackCount: tRows.length,
    filteredCount: tracks.length,
    tracks
  };
}

export async function getLibraryStats() {
  if (statsCache.data && statsCache.expiresAt > Date.now()) return statsCache.data;
  const { rows } = await pool.query(`
    SELECT
      (SELECT COUNT(*)::int FROM music.tracks) AS total_tracks,
      (SELECT COUNT(*)::int FROM music.tracks WHERE is_liked = TRUE) AS liked_tracks,
      (SELECT COUNT(*)::int FROM music.playlists) AS total_playlists,
      (SELECT COUNT(*)::int FROM music.lyrics_cache) AS cached_lyrics
  `);
  const r = rows[0] || {};
  const data = {
    totalTracks: r.total_tracks || 0,
    likedTracks: r.liked_tracks || 0,
    totalPlaylists: r.total_playlists || 0,
    cachedLyrics: r.cached_lyrics || 0,
    storage: 'PostgreSQL (schema: music)'
  };
  statsCache = { data, expiresAt: Date.now() + 10_000 };
  return data;
}
