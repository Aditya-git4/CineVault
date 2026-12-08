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
 * - Pieces live on a disk-backed volume (`/data`), never in memory. A tmpfs
 *   here used to count against the container's 1 GiB memory limit, so large
 *   movies OOM-killed the bridge partway through playback.
 */

import fs from 'node:fs';
import http from 'node:http';
import crypto from 'node:crypto';
import path from 'node:path';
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
// A stalled magnet used to pin an ExoPlayer request for a full minute, after
// which the Cloudflare tunnel answered 502 and the app showed "stream expired".
// Fail fast instead so the app can advance to the next ranked source.
const METADATA_TIMEOUT_MS = Math.max(4_000, Number(process.env.TORRENT_METADATA_TIMEOUT_MS || 12000));
// A torrent with zero peers after this long will not deliver metadata in any
// realistic time on the production host; drop it instead of waiting.
const NO_PEERS_TIMEOUT_MS = Math.max(3_000, Number(process.env.TORRENT_NO_PEERS_TIMEOUT_MS || 8000));
// The probe endpoint is deliberately tighter than playback: it exists so the
// backend can rank verified sources before the app ever opens a stream.
const PROBE_TIMEOUT_MS = Math.max(3_000, Number(process.env.TORRENT_PROBE_TIMEOUT_MS || 12000));
const PROBE_NO_PEERS_TIMEOUT_MS = Math.max(2_000, Number(process.env.TORRENT_PROBE_NO_PEERS_TIMEOUT_MS || 8000));
const PROBE_READ_TIMEOUT_MS = Math.max(2_000, Number(process.env.TORRENT_PROBE_READ_TIMEOUT_MS || 6000));
const PROBE_READ_BYTES = Math.max(64 * 1024, Number(process.env.TORRENT_PROBE_READ_BYTES || 512 * 1024));
// Read long enough to measure throughput instead of just "a first chunk
// arrived". Torrentio ranks by speed, so a 20 KB/s swarm must not look as good
// as a 2 MB/s one merely because both returned one piece.
const PROBE_READ_DURATION_MS = Math.max(250, Number(process.env.TORRENT_PROBE_READ_DURATION_MS || 1500));
// How long a probe verdict stays reusable for the same file. Warm sessions can
// briefly show zero peers after a probe deselects its pieces; remembering that
// the file delivered bytes keeps a later resolve from mislabelling it dead.
const PROBE_CACHE_TTL_MS = Math.max(30_000, Number(process.env.TORRENT_PROBE_CACHE_TTL_MS || 300_000));
// Each active torrent keeps every piece it downloaded, so bound how many exist
// at once. Keep this in step with the verifier's probe concurrency: a probe
// holds a reader slot while it runs, so a lower bridge limit makes the extra
// concurrent probes fail as "bridge at capacity" and hides playable sources.
// Pieces live on disk now, so eight sessions cost heap, not gigabytes of RAM.
const MAX_ACTIVE_TORRENTS = Math.max(1, Number(process.env.TORRENT_MAX_ACTIVE || 8));
// WebTorrent writes pieces through an fs chunk store. This MUST be a real
// volume, not a tmpfs: tmpfs pages are charged to the container's memory
// cgroup, so a movie larger than the memory limit kills the bridge mid-stream.
const DOWNLOAD_DIR = String(process.env.TORRENT_DOWNLOAD_DIR || '/data');
// A single 4K remux would fill the disk and stall every other stream. Torrentio
// already filters by size, but the bridge enforces its own hard ceiling so a
// misconfigured caller cannot exhaust the host.
const MAX_FILE_BYTES = Math.max(512 * 1024 * 1024, Number(process.env.TORRENT_MAX_FILE_BYTES || 3221225472));
// A stuck client (phone sleeps, tunnel stalls) can keep a reader slot forever.
// Bound concurrent readers per torrent and abort a stream that stops flowing.
const MAX_READERS_PER_TORRENT = Math.max(1, Number(process.env.TORRENT_MAX_READERS_PER_TORRENT || 4));
const STREAM_IDLE_TIMEOUT_MS = Math.max(5_000, Number(process.env.TORRENT_STREAM_IDLE_TIMEOUT_MS || 25_000));
// Pieces are pruned when sessions are evicted, but a long tail of abandoned
// sessions can still fill the volume. Sweep the store and evict idle sessions
// once it crosses this watermark (0 disables the sweeper).
const CACHE_MAX_BYTES = Math.max(0, Number(process.env.TORRENT_CACHE_MAX_BYTES || 6 * 1024 * 1024 * 1024));
const CACHE_SWEEP_INTERVAL_MS = Math.max(10_000, Number(process.env.TORRENT_CACHE_SWEEP_INTERVAL_MS || 60_000));
// A SIGKILL/OOM restart leaves piece files behind. No sessions survive the
// process, so the store is always safe to clear on boot.
const CLEAN_START = !['0', 'false', 'no'].includes(String(process.env.TORRENT_CLEAN_START || '').toLowerCase());

const VIDEO_EXTENSIONS = ['.mp4', '.mkv', '.webm', '.m4v', '.mov', '.avi'];

const MIME_BY_EXT = {
  '.mp4': 'video/mp4',
  '.m4v': 'video/mp4',
  '.mkv': 'video/x-matroska',
  '.webm': 'video/webm',
  '.mov': 'video/quicktime',
  '.avi': 'video/x-msvideo'
};

function emptyDirectory(dir) {
  let entries = [];
  try {
    entries = fs.readdirSync(dir);
  } catch {
    // The directory may not exist yet; `mkdir` below creates it.
  }
  // Clear the contents instead of the directory itself: `/data` is often a
  // mountpoint, and removing it can fail with EBUSY.
  for (const entry of entries) {
    try {
      fs.rmSync(path.join(dir, entry), { recursive: true, force: true });
    } catch {
      // Best effort: a file may be locked or already gone.
    }
  }
  try {
    fs.mkdirSync(dir, { recursive: true });
  } catch {
    // The download directory is created below if this fails.
  }
}

/**
 * Bytes actually allocated on disk. WebTorrent pre-creates sparse files, so
 * `stat.size` over-reports what a partially downloaded movie occupies;
 * `stat.blocks` is the real allocation on Linux.
 */
async function directoryUsageBytes(dir) {
  let total = 0;
  const stack = [dir];
  while (stack.length > 0) {
    const current = stack.pop();
    let entries;
    try {
      entries = await fs.promises.readdir(current, { withFileTypes: true });
    } catch {
      continue;
    }
    for (const entry of entries) {
      const full = path.join(current, entry.name);
      if (entry.isDirectory()) {
        stack.push(full);
        continue;
      }
      if (!entry.isFile()) continue;
      try {
        const stat = await fs.promises.stat(full);
        total += Number.isFinite(stat.blocks) && stat.blocks > 0
          ? stat.blocks * 512
          : Number(stat.size || 0);
      } catch {
        // A file can disappear while eviction is running.
      }
    }
  }
  return total;
}

const RESOLVED_DOWNLOAD_DIR = path.resolve(DOWNLOAD_DIR);
// Never wipe a filesystem root, even if someone misconfigures the path.
if (CLEAN_START && RESOLVED_DOWNLOAD_DIR !== path.parse(RESOLVED_DOWNLOAD_DIR).root) {
  emptyDirectory(RESOLVED_DOWNLOAD_DIR);
}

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

/**
 * Extract the BitTorrent info hash from a magnet URI. Sessions are keyed by
 * infoHash rather than the full magnet because Torrentio and Nyaa build
 * different magnet strings (different trackers / display names) for the same
 * torrent, which used to make WebTorrent reject the second add as a duplicate.
 */
function extractInfoHash(magnet = '') {
  const match = /xt=urn:btih:([a-f0-9]{40}|[a-z2-7]{32})/i.exec(String(magnet || ''));
  if (!match) return '';
  const raw = match[1].toLowerCase();
  if (raw.length === 40) return raw;
  try {
    // Base32 info hashes are rare but legal; normalise them to hex so the key
    // matches the hex form used by every other caller.
    const alphabet = 'abcdefghijklmnopqrstuvwxyz234567';
    let bits = '';
    for (const char of raw) {
      const index = alphabet.indexOf(char);
      if (index < 0) return '';
      bits += index.toString(2).padStart(5, '0');
    }
    let hex = '';
    for (let i = 0; i + 4 <= bits.length; i += 4) {
      hex += parseInt(bits.slice(i, i + 4), 2).toString(16);
    }
    return hex.length === 40 ? hex : '';
  } catch {
    return '';
  }
}

function sessionKey(magnet) {
  return extractInfoHash(magnet) || hashMagnet(magnet);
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

/**
 * Destroy a torrent and wait (briefly) for WebTorrent to release its store.
 * The previous fire-and-forget destroy could race the next `client.add` and
 * surface as "Cannot add duplicate torrent".
 */
async function destroySession(hash, session, reason = '') {
  sessions.delete(hash);
  const torrent = session?.torrent;
  if (!torrent) return;
  if (reason) {
    console.log(
      `[torrent-bridge] evict ${String(session?.infoHash || hash).slice(0, 12)} ` +
      `reason=${reason} readers=${Number(session?.activeReaders || 0)}`
    );
  }
  try {
    await new Promise((resolve) => {
      let settled = false;
      const finish = () => {
        if (settled) return;
        settled = true;
        resolve();
      };
      // `client.remove` is the documented path and deletes the store too.
      try {
        if (typeof client.remove === 'function') {
          client.remove(torrent, { destroyStore: true }, finish);
        } else if (typeof torrent.destroy === 'function') {
          const result = torrent.destroy({ destroyStore: true }, finish);
          if (result && typeof result.then === 'function') result.then(finish, finish);
        } else {
          finish();
        }
      } catch {
        finish();
      }
      setTimeout(finish, 1500).unref?.();
    });
  } catch {
    // A destroy failure must never take down the bridge.
  }
}

function cleanupIdle() {
  const now = Date.now();
  for (const [hash, session] of sessions.entries()) {
    if (now - session.lastAccess < IDLE_TTL_MS) continue;
    // Never destroy a torrent that is actively serving a range request.
    if (Number(session.activeReaders) > 0) continue;
    destroySession(hash, session, 'idle').catch(() => {});
  }
}

setInterval(cleanupIdle, 60_000).unref?.();

// A session that a dead phone/tunnel left behind is normally reaped by the idle
// TTL. This second line of defence bounds the volume even when several
// half-read sessions stay "active": drop the coldest idle ones before the disk
// fills, and never touch a torrent that is still serving a reader.
let cacheSweepRunning = false;
async function sweepCache() {
  if (!CACHE_MAX_BYTES || cacheSweepRunning) return;
  cacheSweepRunning = true;
  try {
    let used = await directoryUsageBytes(DOWNLOAD_DIR);
    if (used <= CACHE_MAX_BYTES) return;
    const target = Math.floor(CACHE_MAX_BYTES * 0.8);
    console.log(
      `[torrent-bridge] cache ${Math.round(used / 1048576)} MB over ` +
      `${Math.round(CACHE_MAX_BYTES / 1048576)} MB; evicting idle torrents`
    );
    const idle = [...sessions.entries()]
      .filter(([, session]) => Number(session.activeReaders) === 0)
      .sort((a, b) => a[1].lastAccess - b[1].lastAccess);
    for (const [hash, session] of idle) {
      if (used <= target) break;
      await destroySession(hash, session, 'cache-pressure');
      used = await directoryUsageBytes(DOWNLOAD_DIR);
    }
    if (used > CACHE_MAX_BYTES) {
      console.warn(
        `[torrent-bridge] cache still ${Math.round(used / 1048576)} MB after eviction; ` +
        'every remaining torrent is being streamed'
      );
    }
  } finally {
    cacheSweepRunning = false;
  }
}

setInterval(() => {
  sweepCache().catch(() => {});
}, CACHE_SWEEP_INTERVAL_MS).unref?.();

async function evictForCapacity() {
  while (sessions.size >= MAX_ACTIVE_TORRENTS) {
    let oldestHash = null;
    let oldest = null;
    for (const [candidateHash, candidate] of sessions.entries()) {
      if (Number(candidate.activeReaders) > 0) continue;
      if (!oldest || candidate.lastAccess < oldest.lastAccess) {
        oldest = candidate;
        oldestHash = candidateHash;
      }
    }
    if (!oldest) {
      const error = new Error('torrent bridge is at capacity; every active torrent is in use');
      error.code = 'BRIDGE_CAPACITY';
      throw error;
    }
    await destroySession(oldestHash, oldest, 'capacity');
  }
}

async function getOrAddTorrent(magnet) {
  const infoHash = extractInfoHash(magnet);
  const hash = infoHash || hashMagnet(magnet);
  const existing = sessions.get(hash);
  if (existing) {
    touch(existing);
    return { session: existing, created: false, key: hash };
  }

  // The same info hash may already be registered on the client under a
  // different magnet string (extra trackers, display name). Reuse it rather
  // than letting WebTorrent throw "Cannot add duplicate torrent".
  let torrent = infoHash
    ? client.torrents.find((candidate) => String(candidate.infoHash || '').toLowerCase() === infoHash)
    : null;

  if (!torrent) {
    await evictForCapacity();
    // `path` is a per-torrent option in WebTorrent; passing it to the client
    // constructor is ignored and the torrent falls back to os.tmpdir().
    torrent = client.add(magnet, { path: DOWNLOAD_DIR });
  }

  const session = {
    magnet,
    infoHash,
    torrent,
    lastAccess: Date.now(),
    activeReaders: 0
  };
  // Keep a permanent error listener: after `ready` the metadata listener is
  // removed, and an unhandled torrent 'error' would otherwise crash the process.
  // A failed torrent is also evicted so the next request retries cleanly
  // instead of serving a permanently broken session.
  torrent.on('error', (err) => {
    console.error(`[torrent-bridge] torrent error: ${err?.message || err}`);
    if (sessions.get(hash) === session && Number(session.activeReaders) === 0) {
      destroySession(hash, session).catch(() => {});
    }
  });
  sessions.set(hash, session);
  return { session, created: true, key: hash };
}

/**
 * Wait for torrent metadata, failing fast when the swarm is empty.
 * `noPeersMs` is intentionally shorter than `timeoutMs`: a magnet with zero
 * peers is almost always dead, and waiting the full timeout only makes the
 * player buffer.
 */
async function waitForMetadata(torrent, {
  timeoutMs = METADATA_TIMEOUT_MS,
  noPeersMs = NO_PEERS_TIMEOUT_MS
} = {}) {
  if (torrent.metadata || torrent.ready) return;
  await new Promise((resolve, reject) => {
    const startedAt = Date.now();
    let settled = false;
    let timer;
    let peerTimer;

    const finish = (error) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      clearInterval(peerTimer);
      torrent.off('ready', onReady);
      torrent.off('error', onError);
      if (error) reject(error);
      else resolve();
    };
    const onReady = () => finish();
    const onError = (err) => finish(err instanceof Error ? err : new Error(String(err)));

    timer = setTimeout(() => finish(new Error('torrent metadata timed out')), timeoutMs);
    peerTimer = setInterval(() => {
      if (torrent.metadata || torrent.ready) return finish();
      if (Date.now() - startedAt >= noPeersMs && Number(torrent.numPeers || 0) === 0) {
        finish(new Error('torrent has no peers'));
      }
    }, 1000);
    peerTimer.unref?.();

    torrent.once('ready', onReady);
    torrent.once('error', onError);
  });
}

/**
 * Read a short sample from the selected file to prove the swarm can actually
 * deliver data, not merely announce metadata. Returns the measured throughput
 * so the verifier can rank a 2 MB/s release above a 30 KB/s one instead of
 * treating "one piece arrived" as equally playable.
 */
async function sampleTorrentFile(file, {
  timeoutMs = PROBE_READ_TIMEOUT_MS,
  bytes = PROBE_READ_BYTES,
  durationMs = PROBE_READ_DURATION_MS
} = {}) {
  const totalSize = Number(file.length) || 0;
  if (totalSize <= 0) throw new Error('empty video file');
  const end = Math.min(totalSize - 1, Math.max(0, bytes - 1));
  return new Promise((resolve, reject) => {
    const startedAt = Date.now();
    let settled = false;
    let stream;
    let timer;
    let bytesRead = 0;
    const finish = (error) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try { stream?.destroy(); } catch { /* ignore */ }
      const elapsedMs = Math.max(1, Date.now() - startedAt);
      if (error) {
        reject(error);
        return;
      }
      resolve({
        bytesRead,
        elapsedMs,
        speedBps: Math.round((bytesRead / elapsedMs) * 1000)
      });
    };
    timer = setTimeout(() => {
      if (bytesRead > 0) finish();
      else finish(new Error('torrent data timed out'));
    }, timeoutMs);
    try {
      stream = file.createReadStream({ start: 0, end });
    } catch (err) {
      return finish(err instanceof Error ? err : new Error(String(err)));
    }
    stream.on('data', (chunk) => {
      bytesRead += chunk.length;
      if (bytesRead >= Math.min(bytes, totalSize) || Date.now() - startedAt >= durationMs) {
        finish();
      }
    });
    stream.once('end', () => finish());
    stream.once('error', (err) => finish(err instanceof Error ? err : new Error(String(err))));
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

  let session;
  let torrent;
  let file;
  try {
    const added = await getOrAddTorrent(magnet);
    session = added.session;
    torrent = session.torrent;
    await waitForMetadata(torrent);
    file = pickVideoFile(torrent, {
      season,
      episode,
      fileIdx: Number.isInteger(fileIdx) && fileIdx >= 0 ? fileIdx : null
    });
  } catch (err) {
    // A failed magnet must not pin a dead torrent in memory. Never evict a
    // session that another request is actively streaming.
    if (session && Number(session.activeReaders) === 0) {
      const key = sessionKey(magnet);
      if (sessions.get(key) === session) await destroySession(key, session, 'metadata-failed');
    }
    const capacity = err?.code === 'BRIDGE_CAPACITY';
    return sendJson(res, capacity ? 503 : 504, {
      error: capacity
        ? 'torrent bridge is busy; retry shortly'
        : `torrent unavailable: ${err?.message || err}`
    });
  }

  if (!file) {
    // A ready torrent with no files at all is broken; drop it so the next
    // request re-handshakes instead of reusing the damaged session.
    if ((!torrent.files || torrent.files.length === 0) && Number(session.activeReaders) === 0) {
      const key = sessionKey(magnet);
      if (sessions.get(key) === session) await destroySession(key, session, 'no-file');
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

  // A retry storm (player timeouts, seeks, tunnel reconnects) used to open
  // dozens of streams against the same weak swarm: every one competed for the
  // same pieces, so none of them finished. Cap readers per torrent and let the
  // idle watchdog below free the slots that a dead client left behind.
  if (Number(session.activeReaders || 0) >= MAX_READERS_PER_TORRENT) {
    res.writeHead(503, {
      'Content-Type': 'application/json',
      'Retry-After': '3'
    });
    return res.end(JSON.stringify({ error: 'too many concurrent readers for this torrent; retry shortly' }));
  }

  res.writeHead(range ? 206 : 200, headers);

  // Mark this session as in-use so LRU eviction / idle cleanup cannot pull the
  // torrent out from under an active ExoPlayer request.
  session.activeReaders = Number(session.activeReaders || 0) + 1;
  touch(session);

  const sessionLabel = String(session.infoHash || sessionKey(magnet)).slice(0, 12);
  const streamStartedAt = Date.now();
  let bytesRead = 0;
  let released = false;
  let idleTimer = null;
  let lastActivityAt = Date.now();

  const releaseReader = (reason = '') => {
    if (released) return;
    released = true;
    if (idleTimer) clearInterval(idleTimer);
    session.activeReaders = Math.max(0, Number(session.activeReaders || 1) - 1);
    touch(session);
    const elapsedMs = Date.now() - streamStartedAt;
    // Keep the log useful without echoing every short probe-like read.
    if (elapsedMs >= 2_000 || reason === 'error' || reason === 'idle-timeout') {
      console.log(
        `[torrent-bridge] stream end ${sessionLabel} range=${start}-${end} ` +
        `bytes=${bytesRead} elapsedMs=${elapsedMs} reason=${reason || 'closed'}`
      );
    }
  };

  console.log(
    `[torrent-bridge] stream start ${sessionLabel} range=${start}-${end} ` +
    `readers=${Number(session.activeReaders)} peers=${Number(torrent.numPeers || 0)}`
  );

  const stream = file.createReadStream({ start, end });

  const tickMs = Math.max(1_000, Math.min(5_000, Math.floor(STREAM_IDLE_TIMEOUT_MS / 3)));
  idleTimer = setInterval(() => {
    if (released) return;
    if (Date.now() - lastActivityAt < STREAM_IDLE_TIMEOUT_MS) return;
    // The client stopped reading (or the swarm stopped delivering) but the
    // socket is still open. Abort instead of pinning the torrent forever.
    releaseReader('idle-timeout');
    try { stream.destroy(new Error('stream idle timeout')); } catch { /* ignore */ }
    try { res.destroy(); } catch { /* ignore */ }
  }, tickMs);
  idleTimer.unref?.();

  stream.on('data', (chunk) => {
    bytesRead += chunk.length;
    lastActivityAt = Date.now();
  });
  stream.on('error', () => {
    releaseReader('error');
    // A store/read failure leaves the session unusable; evict it so the next
    // attempt re-adds the torrent instead of serving corrupt data.
    const key = sessionKey(magnet);
    if (sessions.get(key) === session && Number(session.activeReaders) === 0) {
      destroySession(key, session, 'stream-error').catch(() => {});
    }
    try { res.destroy(); } catch { /* ignore */ }
  });
  stream.on('end', () => releaseReader('done'));
  stream.on('close', () => releaseReader('closed'));
  // `req.close` covers an aborted request; `res.close`/`finish` cover tunnels
  // that close the response without propagating an abort to the request.
  req.on('close', () => {
    releaseReader('request-closed');
    try { stream.destroy(); } catch { /* ignore */ }
  });
  res.on('close', () => {
    releaseReader('client-closed');
    try { stream.destroy(); } catch { /* ignore */ }
  });
  res.on('finish', () => releaseReader('finished'));
  res.on('drain', () => { lastActivityAt = Date.now(); });
  stream.pipe(res);
}

/**
 * Internal probe used by the playback engine's source verifier.
 *
 * Unlike `/stream`, this never returns video: it waits for metadata, selects
 * the same file the stream endpoint would, and reads a small window to prove
 * the swarm can deliver bytes. A JSON `ok:false` is returned for dead
 * sources so the caller can rank the next candidate without a 60-second hang.
 */
async function handleProbe(req, res, url) {
  const magnet = decodeMagnet(url.searchParams.get('magnet'));
  if (!magnet) {
    return sendJson(res, 400, { ok: false, error: 'magnet query parameter is required' });
  }

  const season = Number(url.searchParams.get('season') || 0) || 0;
  const episode = Number(url.searchParams.get('episode') || 0) || 0;
  const fileIdxRaw = url.searchParams.get('fileIdx');
  const fileIdx = fileIdxRaw === null ? null : Number(fileIdxRaw);
  const startedAt = Date.now();

  let session;
  let releaseProbe = null;
  let failed = false;
  let metadataReady = false;
  try {
    const added = await getOrAddTorrent(magnet);
    session = added.session;
    // Hold a reader slot for the duration of the probe so a concurrent add
    // cannot evict this torrent mid-read.
    session.activeReaders = Number(session.activeReaders || 0) + 1;
    let released = false;
    releaseProbe = () => {
      if (released) return;
      released = true;
      session.activeReaders = Math.max(0, Number(session.activeReaders || 1) - 1);
    };

    const probeKey = `${season}|${episode}|${Number.isInteger(fileIdx) ? fileIdx : ''}`;
    // A session that recently delivered bytes for this exact file does not need
    // to re-discover peers. Deselecting pieces after a probe can leave a warm
    // torrent temporarily at zero peers, which used to turn a second resolve
    // into a false "dead source" verdict.
    if (
      session.verifiedKey === probeKey
      && Date.now() - Number(session.verifiedAt || 0) < PROBE_CACHE_TTL_MS
    ) {
      const cachedFile = pickVideoFile(session.torrent, {
        season,
        episode,
        fileIdx: Number.isInteger(fileIdx) && fileIdx >= 0 ? fileIdx : null
      });
      if (cachedFile && Number(cachedFile.length) <= MAX_FILE_BYTES) {
        return sendJson(res, 200, {
          ok: true,
          cached: true,
          infoHash: session.infoHash,
          peers: Number(session.torrent.numPeers || 0),
          speedBps: Number(session.verifiedSpeedBps || 0),
          latencyMs: Date.now() - startedAt,
          file: {
            name: cachedFile.name,
            length: Number(cachedFile.length) || 0,
            mimeType: MIME_BY_EXT[extOf(cachedFile.name)] || 'application/octet-stream'
          }
        });
      }
    }

    await waitForMetadata(session.torrent, {
      timeoutMs: PROBE_TIMEOUT_MS,
      noPeersMs: PROBE_NO_PEERS_TIMEOUT_MS
    });
    metadataReady = true;

    const file = pickVideoFile(session.torrent, {
      season,
      episode,
      fileIdx: Number.isInteger(fileIdx) && fileIdx >= 0 ? fileIdx : null
    });
    if (!file) {
      return sendJson(res, 200, {
        ok: false,
        reason: episode > 0
          ? `no video file matched episode ${episode}`
          : 'no playable video file',
        infoHash: session.infoHash,
        peers: Number(session.torrent.numPeers || 0),
        latencyMs: Date.now() - startedAt
      });
    }
    if (Number(file.length) > MAX_FILE_BYTES) {
      return sendJson(res, 200, {
        ok: false,
        reason: 'file exceeds bridge size limit',
        infoHash: session.infoHash,
        peers: Number(session.torrent.numPeers || 0),
        latencyMs: Date.now() - startedAt
      });
    }

    const sample = await sampleTorrentFile(file);
    session.verifiedAt = Date.now();
    session.verifiedKey = `${season}|${episode}|${Number.isInteger(fileIdx) ? fileIdx : ''}`;
    session.verifiedSpeedBps = sample.speedBps;
    return sendJson(res, 200, {
      ok: true,
      infoHash: session.infoHash,
      peers: Number(session.torrent.numPeers || 0),
      downloadSpeed: Number(session.torrent.downloadSpeed || 0),
      speedBps: sample.speedBps,
      sampleBytes: sample.bytesRead,
      sampleMs: sample.elapsedMs,
      latencyMs: Date.now() - startedAt,
      file: {
        name: file.name,
        length: Number(file.length) || 0,
        mimeType: MIME_BY_EXT[extOf(file.name)] || 'application/octet-stream'
      }
    });
  } catch (err) {
    failed = true;
    const capacity = err?.code === 'BRIDGE_CAPACITY';
    return sendJson(res, 200, {
      ok: false,
      // Metadata success proves the swarm is alive even when the first bytes
      // are slower than the probe window. Callers rank these ahead of sources
      // that never found a peer, so failover does not start with a dead magnet.
      alive: metadataReady,
      reason: capacity ? 'bridge at capacity' : (err?.message || String(err)),
      latencyMs: Date.now() - startedAt
    });
  } finally {
    releaseProbe?.();
    if (!failed && session) {
      // A probe only needs a short sample. Stop the background download so a
      // probed-but-unused torrent does not keep writing pieces until its idle
      // TTL expires.
      try {
        const pieceCount = Number(session.torrent?.pieces?.length || 0);
        if (pieceCount > 0) session.torrent.deselect(0, pieceCount - 1, false);
      } catch {
        // Best effort only.
      }
    }
    // Evict a dead session unless another request is streaming from it.
    if (failed && session && Number(session.activeReaders) === 0) {
      const key = sessionKey(magnet);
      if (sessions.get(key) === session) await destroySession(key, session, 'probe-failed');
    }
  }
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
    const memory = process.memoryUsage();
    return sendJson(res, 200, {
      status: 'healthy',
      ready: true,
      activeTorrents: sessions.size,
      maxActiveTorrents: MAX_ACTIVE_TORRENTS,
      maxReadersPerTorrent: MAX_READERS_PER_TORRENT,
      streamIdleTimeoutMs: STREAM_IDLE_TIMEOUT_MS,
      dataBytes: await directoryUsageBytes(DOWNLOAD_DIR),
      cacheMaxBytes: CACHE_MAX_BYTES,
      heapUsedBytes: memory.heapUsed,
      rssBytes: memory.rss,
      metadataTimeoutMs: METADATA_TIMEOUT_MS,
      downloadSpeed: client.downloadSpeed,
      uploadSpeed: client.uploadSpeed,
      torrents: [...sessions.values()].map((session) => ({
        infoHash: session.infoHash || '',
        peers: Number(session.torrent?.numPeers || 0),
        activeReaders: Number(session.activeReaders || 0),
        progress: Number(session.torrent?.progress || 0),
        speedBps: Number(session.verifiedSpeedBps || 0)
      }))
    });
  }

  if (req.method === 'GET' && url.pathname === '/api/torrent/probe') {
    return handleProbe(req, res, url);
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
