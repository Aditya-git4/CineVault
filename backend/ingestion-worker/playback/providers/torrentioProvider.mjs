/**
 * Torrentio provider adapter (movies + series).
 *
 * Torrentio is a Stremio addon that aggregates public torrent indexes such as
 * ThePirateBay, YTS, 1337x, RARBG's archive, Rutor and EZTV. It returns an
 * `infoHash` per release, which the existing torrent bridge can turn into a
 * seekable HTTP stream without any paid debrid service.
 *
 * Why not scrape 1337x/YTS/EZTV directly? From the production EC2 host those
 * domains answer HTTP 403 to datacenter IPs; Torrentio already indexes them
 * from its own egress and is reachable in ~300 ms.
 *
 * Sources are filtered to what the bridge can actually stream on the 8 GB host:
 * 720p/1080p encodes, sane file sizes, at least one seeder, no cameras/screener
 * rips and no season packs for a single-episode request.
 */

import {
  PLAYBACK_STATUS,
  fetchWithTimeout,
  languageLabel,
  normalizeSource
} from '../types.mjs';

const DEFAULT_TRACKERS = [
  'udp://tracker.opentrackr.org:1337/announce',
  'udp://open.stealth.si:80/announce',
  'udp://tracker.torrent.eu.org:451/announce',
  'udp://tracker.tiny-vps.com:6969/announce'
];

const LANGUAGE_CODE_ALIASES = {
  hindi: 'hi', hin: 'hi',
  english: 'en', eng: 'en',
  tamil: 'ta', tam: 'ta',
  telugu: 'te', tel: 'te',
  malayalam: 'ml', mal: 'ml',
  kannada: 'kn', kan: 'kn',
  bengali: 'bn', ben: 'bn',
  marathi: 'mr', mar: 'mr',
  punjabi: 'pa', pan: 'pa',
  gujarati: 'gu', guj: 'gu',
  urdu: 'ur', urd: 'ur'
};

function normalizeCode(value = '') {
  const text = String(value || '').trim().toLowerCase();
  if (LANGUAGE_CODE_ALIASES[text]) return LANGUAGE_CODE_ALIASES[text];
  return /^[a-z]{2}$/.test(text) ? text : '';
}

/** Parse `💾 2.51 GB` (or `2.51 GB`) into megabytes. */
export function parseSizeMb(text = '') {
  const match = String(text || '').match(/(\d+(?:\.\d+)?)\s*(GiB|GB|MiB|MB)\b/i);
  if (!match) return 0;
  const value = Number(match[1]);
  if (!Number.isFinite(value)) return 0;
  return /^G/i.test(match[2]) ? value * 1024 : value;
}

/** Parse the seeder count from Torrentio's `👤 111` stats line. */
export function parseSeeders(text = '') {
  const raw = String(text || '');
  const emoji = raw.match(/👤\s*(\d+)/u) || raw.match(/(\d+)\s*👤/u);
  if (emoji) return Number(emoji[1]) || 0;
  const labelled = raw.match(/(?:seeders?|seeds?)\s*[:=]?\s*(\d+)/i);
  return labelled ? Number(labelled[1]) || 0 : 0;
}

/** Parse `⚙️ ThePirateBay` / `⚙️ YTS` into the underlying indexer name. */
export function parseIndexer(text = '') {
  const raw = String(text || '');
  const match = raw.match(/⚙️\s*([^\n]+)/u);
  if (match) return match[1].trim();
  const via = raw.match(/\b(?:via|from)\s+([A-Za-z0-9 ._-]{2,32})\s*$/i);
  return via ? via[1].trim() : 'Torrentio';
}

/**
 * Detect which audio languages a release advertises. Explicit words and the
 * Indian/British/US flag emojis Torrentio appends are both used. A generic
 * "dual audio" with no language words keeps its known original language rather
 * than guessing an arbitrary pair.
 */
export function detectAudioLanguages(text = '', originalLanguage = '') {
  const raw = String(text || '');
  const codes = new Set();

  if (/\bhindi\b|\bhin\b|🇮🇳/u.test(raw)) codes.add('hi');
  if (/\benglish\b|\beng\b|🇬🇧|🇺🇸/u.test(raw)) codes.add('en');

  for (const [word, code] of Object.entries(LANGUAGE_CODE_ALIASES)) {
    if (new RegExp(`\\b${word}\\b`, 'i').test(raw)) codes.add(code);
  }

  const dual = /dual[\s-]?audio|multi[\s-]?audio|\b2audio\b|\bmulti\b/iu.test(raw);
  if (dual && codes.size === 0) {
    const original = normalizeCode(originalLanguage);
    if (original) codes.add(original);
  }
  // Indian dual-audio releases are Hindi + English in practice. Only expand
  // when the title/flags already point at India, never for arbitrary media.
  if (dual && codes.has('hi') && !codes.has('en')) codes.add('en');

  return [...codes];
}

export function audioLabelFor(codes = []) {
  if (codes.includes('hi') && codes.includes('en')) return 'Hindi + English';
  if (codes.length === 0) return 'Original';
  return codes.map((code) => languageLabel(code)).join(' + ');
}

const VIDEO_EXTENSIONS = ['.mp4', '.mkv', '.webm', '.m4v', '.mov'];

function extensionOf(name = '') {
  const lower = String(name || '').toLowerCase().split('?')[0];
  return VIDEO_EXTENSIONS.find((ext) => lower.endsWith(ext)) || '';
}

const MIME_BY_EXTENSION = {
  '.mp4': 'video/mp4',
  '.m4v': 'video/mp4',
  '.mkv': 'video/x-matroska',
  '.webm': 'video/webm',
  '.mov': 'video/quicktime'
};

function mimeForExtension(extension = '') {
  return MIME_BY_EXTENSION[String(extension || '').toLowerCase()] || '';
}

function codecOf(text = '') {
  const raw = String(text || '').toLowerCase();
  if (/\bx265\b|\bhevc\b/.test(raw)) return 'x265';
  if (/\bx264\b|\bavc\b/.test(raw)) return 'x264';
  if (/\bav1\b/.test(raw)) return 'AV1';
  if (/\bxvid\b/.test(raw)) return 'XviD';
  return '';
}

function qualityOf(text = '') {
  const raw = String(text || '');
  if (/\b2160p\b|\b4k\b/i.test(raw)) return '4K';
  if (/\b1080p\b/i.test(raw)) return '1080p';
  if (/\b720p\b/i.test(raw)) return '720p';
  if (/\b480p\b/i.test(raw)) return '480p';
  return 'Auto';
}

function heightOf(quality = '') {
  if (quality === '4K') return 2160;
  if (quality === '1080p') return 1080;
  if (quality === '720p') return 720;
  if (quality === '480p') return 480;
  return 0;
}

function isLowQualityRip(text = '') {
  return /\b(cam|hdcam|hdts|telesync|telecine|dvdscr|screener|prehd|predvd)\b/i.test(String(text || ''));
}

/** True when a release is a whole season pack rather than an episode. */
export function isSeasonPack(text = '', { season = 0, episode = 0 } = {}) {
  const raw = String(text || '');
  const wantsEpisode = Number(episode) > 0;
  if (!wantsEpisode) return false;
  const hasRequestedEpisode = Number(season) > 0
    ? new RegExp(`s0?${Number(season)}\\s*e0?${Number(episode)}(?![0-9])`, 'i').test(raw)
    : new RegExp(`\\be(?:p)?0?${Number(episode)}(?![0-9])`, 'i').test(raw);
  if (hasRequestedEpisode) return false;
  return /\b(complete|full season|season\s*\d+\s*(?:complete|full)?)\b/i.test(raw)
    || /s\d{1,2}\s*(?:complete|full)\b/i.test(raw);
}

/**
 * Convert one Torrentio stream entry into a normalized source candidate.
 * Returns null for entries that cannot be streamed by the bridge.
 */
export function parseTorrentioStream(stream, { originalLanguage = '', season = 0, episode = 0 } = {}) {
  const infoHash = String(stream?.infoHash || '').trim().toLowerCase();
  if (!/^[a-f0-9]{40}$/.test(infoHash)) return null;

  const filename = String(stream?.behaviorHints?.filename || '').trim();
  const title = `${stream?.name || ''}\n${stream?.title || ''}\n${filename}`.trim();
  const quality = qualityOf(title);
  const sizeMb = parseSizeMb(title);
  const seeders = parseSeeders(title);
  const indexer = parseIndexer(title);
  const codec = codecOf(title);
  const extension = extensionOf(filename || title);
  const audioCodes = detectAudioLanguages(title, originalLanguage);
  const dual = /dual[\s-]?audio|multi[\s-]?audio|\b2audio\b|\bmulti\b/iu.test(title);
  const audioKind = dual || audioCodes.length > 1 ? 'multi' : 'original';
  const fileIdx = Number(stream?.fileIdx);

  return {
    infoHash,
    fileIdx: Number.isInteger(fileIdx) && fileIdx >= 0 ? fileIdx : null,
    filename,
    title: title.replace(/\s+/g, ' ').trim(),
    quality,
    heightPx: heightOf(quality),
    sizeMb,
    seeders,
    indexer,
    codec,
    extension,
    audioKind,
    audioLanguages: audioCodes,
    audioLanguage: audioLabelFor(audioCodes),
    isSeasonPack: isSeasonPack(title, { season, episode }),
    isLowQuality: isLowQualityRip(title)
  };
}

function buildMagnet(infoHash, name = '') {
  const params = [`xt=urn:btih:${infoHash}`];
  if (name) params.push(`dn=${encodeURIComponent(String(name).slice(0, 120))}`);
  for (const tracker of DEFAULT_TRACKERS) params.push(`tr=${encodeURIComponent(tracker)}`);
  return `magnet:?${params.join('&')}`;
}

function rankLanguage(candidate, audioPreference) {
  const pref = String(audioPreference || '').toLowerCase();
  const langs = candidate.audioLanguages || [];
  if (pref === 'hi' || pref === 'en') {
    if (langs.includes(pref)) return 0;
    if (langs.length > 1) return 1;
    return 2;
  }
  if (pref === 'dual') return langs.length > 1 ? 0 : 2;
  return 0;
}

function pickDiverse(candidates, limit) {
  const picked = [];
  const seen = new Set();
  const add = (candidate) => {
    if (!candidate || seen.has(candidate.infoHash) || picked.length >= limit) return;
    seen.add(candidate.infoHash);
    picked.push(candidate);
  };

  // A Hindi request must not be crowded out by hundreds of English releases
  // (and vice versa), so reserve one slot per detected language first.
  const groups = new Map();
  for (const candidate of candidates) {
    const key = candidate.audioLanguages.length > 0
      ? [...candidate.audioLanguages].sort().join('+')
      : 'unknown';
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(candidate);
  }
  for (const group of groups.values()) add(group[0]);
  for (const candidate of candidates) add(candidate);
  return picked;
}

export class TorrentioProvider {
  constructor({
    baseUrl = 'https://torrentio.strem.fun',
    enabled = true,
    torrentBridgeBaseUrl = '',
    torrentBridgeToken = '',
    tmdbApiKey = '',
    tmdbReadToken = '',
    timeoutMs = 15000,
    tmdbTimeoutMs = 8000,
    maxSources = 8,
    minSeeders = 1,
    maxSizeMb = 2800,
    qualities = ['720p', '1080p'],
    fetchImpl = fetch
  } = {}) {
    this.id = 'torrentio';
    this.displayName = 'Torrentio';
    this.providerCode = 'TORRENTIO';
    this.supportedMediaTypes = ['MOVIE', 'SERIES'];
    this.supportedAudio = ['hi', 'en'];
    this.baseUrl = String(baseUrl || '').trim().replace(/\/+$/, '');
    this.requestedEnabled = Boolean(enabled);
    this.torrentBridgeBaseUrl = String(torrentBridgeBaseUrl || '').trim().replace(/\/+$/, '');
    this.torrentBridgeToken = String(torrentBridgeToken || '');
    this.hasTorrentToken = this.torrentBridgeToken.length >= 16;
    // Mirror NyaaProvider: reporting `enabled` must mean "can actually stream",
    // otherwise the health endpoint advertises a provider that cannot work.
    this.enabled = this.requestedEnabled
      && this.baseUrl.length > 0
      && this.torrentBridgeBaseUrl.length > 0
      && this.hasTorrentToken;
    this.tmdbApiKey = String(tmdbApiKey || '');
    this.tmdbReadToken = String(tmdbReadToken || '').trim().replace(/^Bearer\s+/i, '');
    this.timeoutMs = Math.max(3000, Number(timeoutMs) || 15000);
    this.tmdbTimeoutMs = Math.max(2000, Number(tmdbTimeoutMs) || 8000);
    this.maxSources = Math.max(1, Number(maxSources) || 8);
    this.minSeeders = Math.max(0, Number(minSeeders) || 0);
    this.maxSizeMb = Math.max(300, Number(maxSizeMb) || 2800);
    this.qualities = new Set((Array.isArray(qualities) ? qualities : ['720p', '1080p'])
      .map((value) => String(value).toLowerCase()));
    this.fetchImpl = fetchImpl;
    // TMDB lookups are stable; keep them for a day to keep repeat opens cheap.
    this.imdbCache = new Map();
    this.imdbCacheTtlMs = 24 * 60 * 60 * 1000;
    // matchMedia -> resolveSources carry-over (the engine passes only externalId).
    this.originalLanguageByImdb = new Map();
  }

  get isConfigured() {
    return Boolean(this.baseUrl && this.torrentBridgeBaseUrl && this.hasTorrentToken);
  }

  /**
   * Health check used by the Server diagnostics screen. The previous absence of
   * this method made `PlaybackHealthMonitor` report
   * "provider.checkHealth is not a function", which looked like a playback
   * outage even when Torrentio was serving streams.
   */
  async checkHealth() {
    if (!this.requestedEnabled) {
      return { healthy: false, configured: this.isConfigured, enabled: false, message: 'Disabled via TORRENTIO_ENABLED=false' };
    }
    if (!this.isConfigured) {
      return {
        healthy: false,
        configured: false,
        enabled: false,
        message: 'TORRENTIO requires TORRENT_BRIDGE_BASE_URL + a >=16-char token.'
      };
    }
    const started = Date.now();
    try {
      const payload = await this.fetchJson(`${this.baseUrl}/stream/movie/tt0111161.json`);
      const streams = Array.isArray(payload?.streams) ? payload.streams : [];
      return {
        healthy: streams.length > 0,
        configured: true,
        enabled: true,
        latencyMs: Date.now() - started,
        message: streams.length > 0 ? 'Torrentio reachable' : 'Torrentio returned no streams'
      };
    } catch (err) {
      return {
        healthy: false,
        configured: true,
        enabled: true,
        latencyMs: Date.now() - started,
        message: err?.name === 'AbortError' ? 'Torrentio timed out' : (err?.message || 'Torrentio unreachable')
      };
    }
  }

  async fetchJson(url) {
    const response = await fetchWithTimeout(
      this.fetchImpl,
      url,
      { method: 'GET', headers: { Accept: 'application/json', 'User-Agent': 'CineVault/1.0' } },
      this.timeoutMs
    );
    if (!response.ok) {
      const error = new Error(`Torrentio returned HTTP ${response.status}`);
      error.status = response.status;
      throw error;
    }
    return response.json();
  }

  /**
   * Resolve the IMDb ID and original language through TMDB. Torrentio keys its
   * catalogue by IMDb, while the app only knows the TMDB ID.
   */
  async resolveImdbMetadata(target, knownIds = {}) {
    const tmdbId = String(knownIds.tmdbId || target.tmdbId || '').trim();
    const type = String(target.mediaType || 'MOVIE').toUpperCase() === 'SERIES' ? 'tv' : 'movie';
    const cacheKey = `${type}:${tmdbId || knownIds.imdbId || ''}`;
    const cached = this.imdbCache.get(cacheKey);
    if (cached && Date.now() - cached.savedAt < this.imdbCacheTtlMs) {
      return cached.value;
    }

    let imdbId = String(knownIds.imdbId || target.imdbId || '').trim();
    let originalLanguage = '';

    if (tmdbId && (this.tmdbReadToken || this.tmdbApiKey)) {
      try {
        const url = new URL(`https://api.themoviedb.org/3/${type}/${tmdbId}`);
        url.searchParams.set('append_to_response', 'external_ids');
        if (!this.tmdbReadToken && this.tmdbApiKey) url.searchParams.set('api_key', this.tmdbApiKey);
        const response = await fetchWithTimeout(
          this.fetchImpl,
          url.toString(),
          {
            method: 'GET',
            headers: {
              Accept: 'application/json',
              ...(this.tmdbReadToken ? { Authorization: `Bearer ${this.tmdbReadToken}` } : {})
            }
          },
          this.tmdbTimeoutMs
        );
        if (response.ok) {
          const data = await response.json();
          imdbId = imdbId || String(data?.external_ids?.imdb_id || '').trim();
          originalLanguage = String(data?.original_language || '').trim().toLowerCase();
        }
      } catch {
        // Fall back to a caller-supplied IMDb ID; a TMDB hiccup must not make
        // the whole provider unusable.
      }
    }

    const value = { imdbId, originalLanguage };
    if (imdbId || originalLanguage) {
      this.imdbCache.set(cacheKey, { value, savedAt: Date.now() });
      if (this.imdbCache.size > 500) {
        const oldest = [...this.imdbCache.entries()].sort((a, b) => a[1].savedAt - b[1].savedAt)[0];
        if (oldest) this.imdbCache.delete(oldest[0]);
      }
    }
    return value;
  }

  async matchMedia(target, knownIds = {}) {
    if (!this.supportedMediaTypes.includes(String(target.mediaType || 'MOVIE').toUpperCase())) return null;
    const { imdbId, originalLanguage } = await this.resolveImdbMetadata(target, knownIds);
    if (!imdbId) return null;
    if (originalLanguage) {
      this.originalLanguageByImdb.set(imdbId.toLowerCase(), originalLanguage);
    }
    return {
      externalId: `${String(target.mediaType).toUpperCase() === 'SERIES' ? 'series' : 'movie'}:${imdbId}`,
      title: target.title,
      originalLanguage,
      reason: 'KNOWN_EXTERNAL_ID'
    };
  }

  async resolveSources({
    externalId = '',
    season = 0,
    episode = 0,
    audioPreference = 'auto',
    mediaType = ''
  } = {}) {
    if (!this.enabled || !this.isConfigured) {
      return {
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'Torrentio is not configured (base URL or torrent bridge missing).'
      };
    }

    const raw = String(externalId || '');
    const [, prefix, bareId] = raw.match(/^(movie|series):(.+)$/i) || [];
    const effectiveType = prefix
      ? prefix.toLowerCase()
      : String(mediaType || '').toUpperCase() === 'SERIES' ? 'series' : 'movie';
    const imdbId = String(bareId || raw).trim();
    if (!/^tt\d+$/i.test(imdbId)) {
      return {
        status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'Torrentio needs an IMDb ID; none was resolved for this title.'
      };
    }
    if (effectiveType === 'series' && (Number(season) <= 0 || Number(episode) <= 0)) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'A season and episode are required for series playback.'
      };
    }

    const idPath = effectiveType === 'series'
      ? `${imdbId}:${Number(season)}:${Number(episode)}`
      : imdbId;
    const url = `${this.baseUrl}/stream/${effectiveType}/${idPath}.json`;

    let payload;
    try {
      payload = await this.fetchJson(url);
    } catch (err) {
      return {
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: `Torrentio could not be reached: ${err?.message || err}`
      };
    }

    // The ID carries no original-language metadata; use the title's own words
    // and the TMDB original language captured during matchMedia.
    const originalLanguage = this.originalLanguageByImdb.get(imdbId.toLowerCase()) || '';
    const candidates = (Array.isArray(payload?.streams) ? payload.streams : [])
      .map((stream) => parseTorrentioStream(stream, {
        originalLanguage,
        season: Number(season) || 0,
        episode: Number(episode) || 0
      }))
      .filter(Boolean)
      .filter((candidate) => !candidate.isLowQuality)
      .filter((candidate) => !candidate.isSeasonPack)
      .filter((candidate) => candidate.seeders >= this.minSeeders)
      .filter((candidate) => candidate.sizeMb > 0 && candidate.sizeMb <= this.maxSizeMb)
      .filter((candidate) => this.qualities.has(candidate.quality.toLowerCase()));

    if (candidates.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'Torrentio had no healthy 720p/1080p release under the size limit.'
      };
    }

    // `auto` (the movie/series default) means "Hindi for Indian originals,
    // English otherwise". If the catalogue has no English release at all, fall
    // back to the only language present instead of returning an empty list.
    const requested = String(audioPreference || '').toLowerCase();
    let effectivePreference;
    if (requested === 'hi' || requested === 'en' || requested === 'dual') {
      effectivePreference = requested;
    } else {
      const hindiOnly = candidates.filter((candidate) =>
        candidate.audioLanguages.length === 1 && candidate.audioLanguages[0] === 'hi').length;
      const englishOnly = candidates.filter((candidate) =>
        candidate.audioLanguages.length === 1 && candidate.audioLanguages[0] === 'en').length;
      if (originalLanguage === 'hi') effectivePreference = 'hi';
      else if (originalLanguage === 'en') effectivePreference = 'en';
      // Without TMDB metadata, a catalogue dominated by Hindi-only releases is
      // almost certainly an Indian title; otherwise default to English.
      else effectivePreference = hindiOnly > englishOnly ? 'hi' : 'en';
    }

    const ranked = candidates
      .map((candidate) => ({
        candidate,
        languageRank: rankLanguage(candidate, effectivePreference),
        qualityRank: candidate.heightPx || 0
      }))
      .sort((a, b) => (
        a.languageRank - b.languageRank
        || b.qualityRank - a.qualityRank
        || b.candidate.seeders - a.candidate.seeders
        || a.candidate.sizeMb - b.candidate.sizeMb
      ))
      .map((entry) => entry.candidate);

    const selected = pickDiverse(ranked, this.maxSources);
    const sources = selected.map((candidate) => {
      const magnet = buildMagnet(candidate.infoHash, candidate.filename || candidate.title);
      const bridgeUrl = new URL(`${this.torrentBridgeBaseUrl}/api/torrent/stream`);
      bridgeUrl.searchParams.set('magnet', Buffer.from(magnet, 'utf8').toString('base64url'));
      if (Number(season) > 0) bridgeUrl.searchParams.set('season', String(Number(season)));
      if (Number(episode) > 0) bridgeUrl.searchParams.set('episode', String(Number(episode)));
      if (candidate.fileIdx !== null) bridgeUrl.searchParams.set('fileIdx', String(candidate.fileIdx));

      return normalizeSource({
        provider: 'Torrentio',
        sourceProviderId: 'torrentio:torrent',
        uri: bridgeUrl.toString(),
        quality: candidate.quality,
        heightPx: candidate.heightPx,
        format: candidate.extension ? candidate.extension.slice(1) : '',
        // The bridge URL has no file extension, so pass an explicit MIME type;
        // otherwise ExoPlayer received `UNKNOWN`/null for every Torrentio MKV.
        mimeType: mimeForExtension(candidate.extension),
        codec: candidate.codec,
        sizeLabel: candidate.sizeMb > 0
          ? `${(candidate.sizeMb / 1024).toFixed(2)} GB`
          : '',
        audioLanguage: candidate.audioLanguage,
        audioLanguages: candidate.audioLanguages,
        audioKind: candidate.audioKind,
        audioTitle: candidate.title,
        headers: { 'X-Internal-Token': this.torrentBridgeToken },
        streamId: `torrentio:${candidate.infoHash}:${candidate.fileIdx ?? 0}`
      });
    }).filter(Boolean);

    if (sources.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'Torrentio releases could not be normalized into playable sources.'
      };
    }

    const availableCodes = [...new Set(sources.flatMap((source) => source.audioLanguages || []))];
    const languageOptions = availableCodes.map((code) => ({
      id: code,
      label: languageLabel(code),
      languageCode: code
    }));
    if (languageOptions.length === 0) {
      languageOptions.push({ id: 'multi', label: 'Multi Audio', languageCode: 'multi' });
    }
    const preferred = effectivePreference;
    const activeLanguageId = languageOptions.some((option) => option.id === preferred)
      ? preferred
      : languageOptions[0]?.id || '';

    return {
      status: PLAYBACK_STATUS.AVAILABLE,
      sources,
      subtitles: [],
      languages: languageOptions,
      activeLanguageId,
      message: `Torrentio torrent ${sources[0]?.quality || ''}`.trim()
    };
  }
}
