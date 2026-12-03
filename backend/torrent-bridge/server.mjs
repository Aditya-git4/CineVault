/**
 * CineVault torrent fallback bridge.
 *
 * Turns a magnet URI into a seekable HTTP video stream so the existing
 * PlaybackEngine / ExoPlayer stack can play releases that AnimeTosho only
 * publishes as torrents.
 *
 * Contract (internal only, behind `X-Internal-Token`):
 *   GET /api/torrent/stream?magnet=<base64url>&season=&episode=  -> 200/206 video
 *   GET /api/torrent/health                                       -> JSON health
 *
 * Design notes
 * - Selects the video file matching the requested episode; falls back to the
 *   largest video file when no episode is supplied.
 * - Supports HTTP Range so ExoPlayer can seek; `webtorrent` reads pieces on
 *   demand and prioritises the requested window.
 * - Never serves non-video files and never accepts non-magnet input.
 * - Torrents are kept for a short idle TTL so consecutive range requests and
 *   adjacent episodes do not re-handshake.
 */

import http from 'node:http';
import crypto from 'node:crypto';
import WebTorrent from 'webtorrent';

// A single malformed or unsupported torrent must never take down the whole
// bridge (which would break every concurrent stream). Log and keep serving.
process.on('unhandledRejection', (err) => {
  console.error(`[torrent-bridge] unhandled rejection: ${err?.message || err}`);
});
process.on('uncaughtException', (err) => {
  console.error(`[torrent-bridge] uncaught exception: ${err?.message || err}`);
});

const PORT = Number(process.env.TORRENT_BRIDGE_PORT || 8098);
const TOKEN = String(process.env.TORRENT_BRIDGE_INTERNAL_TOKEN || '').trim();
const MIN_TOKEN_LEN = 16;
const DEV_NO_AUTH = ['1', 'true', 'yes'].includes(String(process.env.TORRENT_BRIDGE_DEV_NO_AUTH || '').toLowerCase());
const IDLE_TTL_MS = Math.max(60_000, Number(process.env.TORRENT_IDLE_TTL_SECONDS || 1800) * 1000);
const METADATA_TIMEOUT_MS = Math.max(10_000, Number(process.env.TORRENT_METADATA_TIMEOUT_MS || 60000));
// Each active torrent keeps the whole file on the tmpfs, so bound how many
// exist at once. Episodes are typically ~1.5 GB; two leaves headroom on an
// 8 GB host while still allowing a prefetched next episode.
const MAX_ACTIVE_TORRENTS = Math.max(1, Number(process.env.TORRENT_MAX_ACTIVE || 2));
// WebTorrent writes pieces through an fs chunk store; keep them on the tmpfs
// mount so a runaway download cannot fill the container's writable layer.
const DOWNLOAD_DIR = String(process.env.TORRENT_DOWNLOAD_DIR || '/data');
// A single 4K remux would fill the tmpfs and stall every other stream. Torrentio
// already filters by size, but the bridge enforces its own hard ceiling so a
// misconfigured caller cannot exhaust the host. The compose tmpfs is 4 GiB, so
// cap a single file at 3 GiB and leave room for WebTorrent scratch space.
const MAX_FILE_BYTES = Math.max(512 * 1024 * 1024, Number(process.env.TORRENT_MAX_FILE_BYTES || 3221225472));

const VIDEO_EXTENSIONS = ['.mp4', '.mkv', '.webm', '.m4v', '.mov', '.avi'];

const MIME_BY_EXT = {
  '.mp4': 'video/mp4',
  '.m4v': 'video/mp4',
  '.mkv': 'video/x-matroska',
  '.webm': 'video/webm',
  '.mov': 'video/quicktime',
  '.avi': 'video/x-msvideo'
};

const client = new WebTorrent({ maxConns: 55, path: DOWNLOAD_DIR });
const sessions = new Map();

client.on('error', (err) => {
  console.error(`[torrent-bridge] client error: ${err?.message || err}`);
});

function isVideo(name = '') {
  const lower = String(name).toLowerCase();
  return VIDEO_EXTENSIONS.some((ext) => lower.endsWith(ext));
}

function extOf(name = '') {
  const lower = String(name).toLowerCase();
  return VIDEO_EXTENSIONS.find((ext) => lower.endsWith(ext)) || '';
}

function hashMagnet(magnet) {
  return crypto.createHash('sha1').update(magnet).digest('hex');
}

function decodeMagnet(raw) {
  if (!raw) return '';
  const value = String(raw).trim();
  if (value.startsWith('magnet:')) return value;
  try {
    const decoded = Buffer.from(value, 'base64url').toString('utf8');
    return decoded.startsWith('magnet:') ? decoded : '';
  } catch {
    return '';
  }
}

function requireAuth(req) {
  if (DEV_NO_AUTH) return true;
  if (TOKEN.length < MIN_TOKEN_LEN) return false;
  const provided = String(req.headers['x-internal-token'] || '');
  if (provided.length !== TOKEN.length) return false;
  return crypto.timingSafeEqual(Buffer.from(provided), Buffer.from(TOKEN));
}

function sendJson(res, status, payload) {
  res.writeHead(status, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify(payload));
}

function parseRange(rangeHeader, totalSize) {
  const match = /^bytes=(\d*)-(\d*)$/i.exec(String(rangeHeader || '').trim());
  if (!match) return null;
  const startRaw = match[1];
  const endRaw = match[2];
  let start;
  let end;
  if (startRaw === '' && endRaw === '') return null;
  if (startRaw === '') {
    // suffix range: last N bytes
    const suffix = Number(endRaw);
    if (!Number.isFinite(suffix) || suffix <= 0) return null;
    start = Math.max(0, totalSize - suffix);
    end = totalSize - 1;
  } else {
    start = Number(startRaw);
    end = endRaw === '' ? totalSize - 1 : Number(endRaw);
  }
  if (!Number.isFinite(start) || !Number.isFinite(end) || start < 0 || end < start) return null;
  if (start >= totalSize) return { invalid: true };
  return { start, end: Math.min(end, totalSize - 1) };
}

/** Score how strongly a file name identifies the requested episode. */
function episodeScore(name, season, episode) {
  const lower = String(name || '').toLowerCase();
  const ep = Number(episode);
  if (!Number.isFinite(ep) || ep <= 0) return 0;

  const seasonNum = Number(season) || 0;
  if (seasonNum > 0) {
    const se = new RegExp(`s0?${seasonNum}\\s*e0?${ep}(?![0-9])`, 'i');
    if (se.test(lower)) return 3;
  }
  if (new RegExp(`\\be(?:p)?0?${ep}(?![0-9])`, 'i').test(lower)) return 2;
  if (new RegExp(`[-_ ]0*${ep}(?=[\\s._\\[(]|v\\d|$)`, 'i').test(lower)) return 2;
  if (new RegExp(`[\\[(]0*${ep}[\\])]`).test(lower)) return 1;
  // Bare numeric filenames such as `05.mp4` inside a batch folder.
  if (new RegExp(`\\b0*${ep}\\b`).test(lower)) return 1;
  return 0;
}

function pickVideoFile(torrent, { season = 0, episode = 0, fileIdx = null } = {}) {
  const files = (torrent.files || []).filter((file) => isVideo(file.name));
  if (files.length === 0) return null;

  // Torrentio tells us the exact file inside a multi-file torrent. Trust it
  // when it points at a real video; it avoids guessing from filenames.
  if (Number.isInteger(fileIdx) && fileIdx >= 0) {
    const exact = (torrent.files || [])[fileIdx];
    if (exact && isVideo(exact.name)) return exact;
  }

  if (Number(episode) > 0) {
    const matched = files
      .map((file) => ({ file, score: episodeScore(file.name, season, episode) }))
      .filter((entry) => entry.score > 0)
      .sort((a, b) => (b.score - a.score) || (b.file.length - a.file.length));
    if (matched.length > 0) return matched[0].file;
    // A single-file torrent cannot be the wrong episode.
    if (files.length === 1) return files[0];
    return null;
  }

  return files.reduce((best, file) => (file.length > best.length ? file : best), files[0]);
}

function touch(session) {
  session.lastAccess = Date.now();
}

function destroySession(hash, session) {
  sessions.delete(hash);
  try {
    session.torrent.destroy();
  } catch {
    // ignore
  }
}

function cleanupIdle() {
  const now = Date.now();
  for (const [hash, session] of sessions.entries()) {
    if (now - session.lastAccess < IDLE_TTL_MS) continue;
    destroySession(hash, session);
  }
}

setInterval(cleanupIdle, 60_000).unref?.();

function getOrAddTorrent(magnet) {
  const hash = hashMagnet(magnet);
  const existing = sessions.get(hash);
  if (existing) {
    touch(existing);
    return { session: existing, created: false };
  }

  // Bound tmpfs usage: drop the least-recently-used torrent before adding.
  while (sessions.size >= MAX_ACTIVE_TORRENTS) {
    let oldestHash = null;
    let oldest = null;
    for (const [candidateHash, candidate] of sessions.entries()) {
      if (!oldest || candidate.lastAccess < oldest.lastAccess) {
        oldest = candidate;
        oldestHash = candidateHash;
      }
    }
    if (!oldest) break;
    destroySession(oldestHash, oldest);
  }

  const session = {
    magnet,
    // `path` is a per-torrent option in WebTorrent; passing it to the client
    // constructor is ignored and the torrent falls back to os.tmpdir().
    torrent: client.add(magnet, { path: DOWNLOAD_DIR }),
    lastAccess: Date.now()
  };
  // Keep a permanent error listener: after `ready` the metadata listener is
  // removed, and an unhandled torrent 'error' would otherwise crash the process.
  // A failed torrent is also evicted so the next request retries cleanly
  // instead of serving a permanently broken session.
  session.torrent.on('error', (err) => {
    console.error(`[torrent-bridge] torrent error: ${err?.message || err}`);
    if (sessions.get(hash) === session) destroySession(hash, session);
  });
  sessions.set(hash, session);
  return { session, created: true };
}

async function waitForMetadata(torrent) {
  if (torrent.metadata || torrent.ready) return;
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      cleanup();
      reject(new Error('torrent metadata timed out'));
    }, METADATA_TIMEOUT_MS);
    const onReady = () => {
      clearTimeout(timer);
      cleanup();
      resolve();
    };
    const onError = (err) => {
      clearTimeout(timer);
      cleanup();
      reject(err instanceof Error ? err : new Error(String(err)));
    };
    const cleanup = () => {
      torrent.off('ready', onReady);
      torrent.off('error', onError);
    };
    torrent.once('ready', onReady);
    torrent.once('error', onError);
  });
}

async function handleStream(req, res, url) {
  const magnet = decodeMagnet(url.searchParams.get('magnet'));
  if (!magnet) {
    return sendJson(res, 400, { error: 'magnet query parameter is required (magnet URI or base64url)' });
  }

  const season = Number(url.searchParams.get('season') || 0) || 0;
  const episode = Number(url.searchParams.get('episode') || 0) || 0;
  const fileIdxRaw = url.searchParams.get('fileIdx');
  const fileIdx = fileIdxRaw === null ? null : Number(fileIdxRaw);

  let torrent;
  let file;
  try {
    const { session } = getOrAddTorrent(magnet);
    torrent = session.torrent;
    await waitForMetadata(torrent);
    file = pickVideoFile(torrent, {
      season,
      episode,
      fileIdx: Number.isInteger(fileIdx) && fileIdx >= 0 ? fileIdx : null
    });
  } catch (err) {
    // A failed magnet must not pin a dead torrent in memory.
    const hash = hashMagnet(magnet);
    const failed = sessions.get(hash);
    if (failed) destroySession(hash, failed);
    return sendJson(res, 502, { error: `torrent unavailable: ${err?.message || err}` });
  }

  if (!file) {
    // A ready torrent with no files at all is broken; drop it so the next
    // request re-handshakes instead of reusing the damaged session.
    if (!torrent.files || torrent.files.length === 0) {
      const hash = hashMagnet(magnet);
      const broken = sessions.get(hash);
      if (broken) destroySession(hash, broken);
    }
    return sendJson(res, 404, {
      error: episode > 0
        ? `torrent has multiple video files but none matched episode ${episode}`
        : 'torrent contains no playable video file'
    });
  }

  const totalSize = file.length;
  if (totalSize > MAX_FILE_BYTES) {
    return sendJson(res, 413, {
      error: `torrent video file is ${Math.round(totalSize / (1024 * 1024 * 1024) * 10) / 10} GB, above the ${Math.round(MAX_FILE_BYTES / (1024 * 1024 * 1024) * 10) / 10} GB bridge limit`
    });
  }
  const range = parseRange(req.headers.range, totalSize);
  if (range?.invalid) {
    res.writeHead(416, { 'Content-Range': `bytes */${totalSize}` });
    return res.end();
  }

  const start = range ? range.start : 0;
  const end = range ? range.end : totalSize - 1;
  const chunkSize = end - start + 1;

  // createReadStream prioritises exactly the pieces this range needs; calling
  // file.select() here would instead queue the whole file for download.
  const headers = {
    'Content-Type': MIME_BY_EXT[extOf(file.name)] || 'application/octet-stream',
    'Accept-Ranges': 'bytes',
    'Content-Length': String(chunkSize),
    'Cache-Control': 'no-store'
  };
  if (range) headers['Content-Range'] = `bytes ${start}-${end}/${totalSize}`;

  if (req.method === 'HEAD') {
    res.writeHead(range ? 206 : 200, headers);
    return res.end();
  }

  res.writeHead(range ? 206 : 200, headers);

  const stream = file.createReadStream({ start, end });
  stream.on('error', () => {
    // A write failure (e.g. tmpfs full) leaves the store unusable; evict it so
    // the next attempt re-adds the torrent instead of serving corrupt data.
    const hash = hashMagnet(magnet);
    const broken = sessions.get(hash);
    if (broken) destroySession(hash, broken);
    res.destroy();
  });
  req.on('close', () => {
    try { stream.destroy(); } catch { /* ignore */ }
  });
  stream.pipe(res);
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url || '/', 'http://localhost');

  if (req.method === 'GET' && url.pathname === '/') {
    return sendJson(res, 200, {
      service: 'cinevault-torrent-bridge',
      ready: true,
      activeTorrents: sessions.size
    });
  }

  if (!requireAuth(req)) {
    return sendJson(res, TOKEN.length < MIN_TOKEN_LEN && !DEV_NO_AUTH ? 503 : 401, {
      error: TOKEN.length < MIN_TOKEN_LEN && !DEV_NO_AUTH
        ? `TORRENT_BRIDGE_INTERNAL_TOKEN must be at least ${MIN_TOKEN_LEN} characters`
        : 'invalid internal token'
    });
  }

  if (req.method === 'GET' && url.pathname === '/api/torrent/health') {
    return sendJson(res, 200, {
      status: 'healthy',
      ready: true,
      activeTorrents: sessions.size,
      downloadSpeed: client.downloadSpeed,
      uploadSpeed: client.uploadSpeed
    });
  }

  if ((req.method === 'GET' || req.method === 'HEAD') && url.pathname === '/api/torrent/stream') {
    return handleStream(req, res, url);
  }

  return sendJson(res, 404, { error: 'not found' });
});

server.listen(PORT, '0.0.0.0', () => {
  console.log(`[torrent-bridge] listening on :${PORT}`);
});

for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => {
    client.destroy(() => process.exit(0));
  });
}
