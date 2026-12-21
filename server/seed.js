import {
  initDb,
  pool,
  formatTrack,
  upsertPlaylist,
  addTracksToPlaylistBatch,
  getLibraryStats
} from './db.js';
import {
  MOODS,
  searchTracks,
  scrapeTrendingTracks,
  enrichTrackYear
} from './scraper.js';
import { scanLocalFolders } from './localScanner.js';

export async function seedCatalog({ enrichYears = true } = {}) {
  await initDb();
  const localTracks = await scanLocalFolders();

  let totalScraped = 0;

  console.log('[seed] Scraping tangga lagu Trending ke PostgreSQL (schema: music)...');
  try {
    const trending = await scrapeTrendingTracks(20);
    totalScraped += trending.length;
    console.log(`[seed] -> ${trending.length} lagu Trending disimpan.`);
  } catch (err) {
    console.warn('[seed] Gagal scraping Trending:', err.message);
  }

  for (const mood of MOODS) {
    if (mood.id === 'trending') continue;
    const playlistId = `mood-${mood.id}`;
    const { rows } = await pool.query('SELECT COUNT(*)::int AS c FROM music.playlist_tracks WHERE playlist_id = $1', [playlistId]);
    if (rows[0].c >= 8) {
      console.log(`[seed] Playlist ${mood.label} sudah punya ${rows[0].c} lagu, lewati.`);
      continue;
    }

    console.log(`[seed] Scraping mood "${mood.label}"...`);
    try {
      const tracks = await searchTracks(mood.query, { limit: 12, mood: mood.id });
      await upsertPlaylist({
        id: playlistId,
        name: mood.label,
        description: mood.description,
        mood: mood.id,
        coverUrl: tracks[0]?.thumbnailUrl || '',
        isSystem: true
      });
      await addTracksToPlaylistBatch(playlistId, tracks.map(t => t.id));
      totalScraped += tracks.length;
      console.log(`[seed] -> ${tracks.length} lagu disimpan ke "${mood.label}"`);
    } catch (err) {
      console.warn(`[seed] Gagal scraping mood ${mood.id}:`, err.message);
    }
  }

  if (enrichYears) {
    const { rows: missingRows } = await pool.query('SELECT * FROM music.tracks WHERE release_year = 0 OR trend_score = 0 LIMIT 30');
    const missing = missingRows.map(formatTrack);
    if (missing.length > 0) {
      console.log(`[seed] Memperkaya tahun rilis & trend untuk ${missing.length} lagu...`);
      for (let i = 0; i < missing.length; i += 5) {
        await Promise.all(missing.slice(i, i + 5).map(t => enrichTrackYear(t)));
      }
    }
  }

  const stats = await getLibraryStats();
  console.log('[seed] Selesai!', stats);
  return { totalScraped, localTracks: localTracks.length, stats };
}

if (process.argv[1] && process.argv[1].endsWith('seed.js')) {
  seedCatalog({ enrichYears: true })
    .then(() => process.exit(0))
    .catch(err => {
      console.error('[seed] Fatal:', err);
      process.exit(1);
    });
}
