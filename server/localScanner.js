import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { parseFile } from 'music-metadata';
import { getSetting, upsertTrack } from './db.js';

const AUDIO_EXTS = new Set(['.mp3', '.m4a', '.mp4', '.flac', '.ogg', '.opus', '.wav', '.aac', '.webm']);

function walkAudioFiles(dir, out = [], depth = 0) {
  if (depth > 5 || !fs.existsSync(dir)) return out;
  let entries = [];
  try {
    entries = fs.readdirSync(dir, { withFileTypes: true });
  } catch {
    return out;
  }
  for (const ent of entries) {
    const full = path.join(dir, ent.name);
    if (ent.isDirectory()) walkAudioFiles(full, out, depth + 1);
    else if (ent.isFile() && AUDIO_EXTS.has(path.extname(ent.name).toLowerCase())) out.push(full);
  }
  return out;
}

export function getAudioMimeByPath(filePath) {
  const ext = path.extname(filePath || '').toLowerCase();
  const map = {
    '.mp3': 'audio/mpeg',
    '.m4a': 'audio/mp4',
    '.mp4': 'audio/mp4',
    '.flac': 'audio/flac',
    '.ogg': 'audio/ogg',
    '.opus': 'audio/ogg',
    '.wav': 'audio/wav',
    '.aac': 'audio/aac',
    '.webm': 'audio/webm'
  };
  return map[ext] || 'application/octet-stream';
}

// Read-only scanner for user-specified local music folders (writes ZERO cache files to disk)
export async function scanLocalFolders(extraFolders = null) {
  const configured = extraFolders || (await getSetting('local_folders', [])) || [];
  const folders = [...new Set(configured.filter(Boolean))];
  const imported = [];

  for (const folder of folders) {
    const files = walkAudioFiles(folder);
    for (const filePath of files) {
      const hash = crypto.createHash('sha1').update(filePath.toLowerCase()).digest('hex').slice(0, 16);
      const id = `local:${hash}`;
      const baseName = path.basename(filePath, path.extname(filePath));
      let title = baseName;
      let artist = 'Local File';
      let album = path.basename(path.dirname(filePath));
      let durationSec = 0;
      let releaseYear = 0;

      try {
        const meta = await parseFile(filePath, { duration: true });
        if (meta.common?.title) title = meta.common.title;
        if (meta.common?.artist) artist = meta.common.artist;
        if (meta.common?.album) album = meta.common.album;
        if (meta.common?.year) releaseYear = Number(meta.common.year) || 0;
        if (meta.format?.duration) durationSec = Math.round(meta.format.duration);
      } catch {}

      const track = await upsertTrack({
        id,
        source: 'local',
        localPath: filePath,
        title,
        artist,
        album,
        durationSec,
        releaseYear,
        mood: 'local'
      });
      imported.push(track);
    }
  }

  return imported;
}
