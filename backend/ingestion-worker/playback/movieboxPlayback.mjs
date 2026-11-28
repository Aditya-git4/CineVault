/**
 * CineVault Cloud Playback Resolver (MovieBox Adapter for Cloud Run).
 *
 * Responsibilities:
 * - Never sends TMDB/AniList IDs directly to MovieBox endpoints.
 * - Detects unreleased titles cleanly (`NOT_RELEASED`).
 * - Resolves unambiguous MovieBox subject IDs using title, original title, release year, and media type.
 * - Persists ONLY stable `movieboxId` mappings to Firestore (never expiring stream URLs).
 * - Fetches fresh on-demand stream URLs (`/play-info-v2`, `/play-info`, `/stream`), subtitles, and episode metadata.
 */

const NON_MOVIEBOX_PREFIXES = ['tmdb_', 'anilist_', 'imdb_', 'mal_', 'kitsu_'];
const UNRELEASED_STATUSES = new Set([
  'NOT_YET_RELEASED', 'UPCOMING', 'PLANNED', 'IN PRODUCTION',
  'POST PRODUCTION', 'RUMORED', 'PRE-PRODUCTION', 'ANNOUNCED'
]);

export function sanitizeMovieBoxId(raw) {
  const clean = String(raw || '').trim()
    .replace(/^moviebox_movie_/i, '')
    .replace(/^moviebox_series_/i, '')
    .replace(/^moviebox_anime_/i, '')
    .trim();
  if (!clean || clean.length > 128 || /[/\s?]/.test(clean)) return '';
  const lower = clean.toLowerCase();
  if (NON_MOVIEBOX_PREFIXES.some((p) => lower.startsWith(p))) return '';
  return clean;
}

export function normalizeTitle(input) {
  return String(input || '')
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, ' ')
    .trim();
}

export function extractYear(raw) {
  const m = String(raw || '').match(/(19|20)\d{2}/);
  return m ? Number(m[0]) : 0;
}

export function isUnreleased({ releaseDate = '', releaseYear = '', status = '', todayIso = new Date().toISOString().slice(0, 10) }) {
  const normStatus = String(status || '').trim().toUpperCase();
  if (UNRELEASED_STATUSES.has(normStatus)) return true;
  const iso = String(releaseDate || '').trim().slice(0, 10);
  if (/^\d{4}-\d{2}-\d{2}$/.test(iso)) {
    return iso > todayIso;
  }
  const parsedYear = extractYear(releaseYear || releaseDate);
  const todayYear = Number(todayIso.slice(0, 4));
  return parsedYear > todayYear;
}

function diceSimilarity(a, b) {
  if (!a || !b) return 0;
  if (a === b) return 1;
  if (a.length < 2 || b.length < 2) return 0;
  const bigrams = new Map();
  for (let i = 0; i < a.length - 1; i++) {
    const bg = a.slice(i, i + 2);
    bigrams.set(bg, (bigrams.get(bg) || 0) + 1);
  }
  let overlap = 0;
  for (let i = 0; i < b.length - 1; i++) {
    const bg = b.slice(i, i + 2);
    const count = bigrams.get(bg) || 0;
    if (count > 0) {
      overlap++;
      bigrams.set(bg, count - 1);
    }
  }
  return (2 * overlap) / (a.length + b.length - 2);
}

function isTypeCompatible(targetType, candType) {
  const t = String(targetType || 'MOVIE').toUpperCase();
  const c = String(candType || 'MOVIE').toUpperCase();
  if (t === c) return true;
  if (t === 'ANIME' || c === 'ANIME') return true;
  return false;
}

export function selectUnambiguousMatch(target, candidates) {
  if (!Array.isArray(candidates) || candidates.length === 0) return null;
  const targetTitles = Array.from(new Set(
    [target.title, target.originalTitle, ...(target.alternateTitles || [])]
      .map(normalizeTitle)
      .filter(Boolean)
  ));
  if (targetTitles.length === 0) return null;

  const targetYear = extractYear(target.releaseYear || target.releaseDate);
  const scored = [];

  for (const cand of candidates) {
    const rawId = sanitizeMovieBoxId(cand.subjectId || cand.id || cand.movieboxId);
    if (!rawId) continue;
    const candType = String(cand.mediaType || (cand.subjectType === 2 ? 'SERIES' : 'MOVIE')).toUpperCase();
    if (!isTypeCompatible(target.mediaType, candType)) continue;

    const candTitles = Array.from(new Set(
      [cand.title, cand.name, cand.originalTitle].map(normalizeTitle).filter(Boolean)
    ));
    if (candTitles.length === 0) continue;

    const candYear = extractYear(cand.releaseYear || cand.releaseDate || cand.year);
    if (targetYear > 0 && candYear > 0 && Math.abs(targetYear - candYear) > 1) continue;

    let bestSim = 0;
    let exactTitle = false;
    for (const t of targetTitles) {
      for (const c of candTitles) {
        if (t === c) {
          exactTitle = true;
          bestSim = 1.0;
        } else {
          bestSim = Math.max(bestSim, diceSimilarity(t, c));
        }
      }
    }

    const exactYear = targetYear > 0 && candYear === targetYear;
    const nearYear = targetYear > 0 && candYear > 0 && Math.abs(targetYear - candYear) === 1;
    const minSim = exactYear ? 0.86 : nearYear ? 0.92 : 0.96;
    if (bestSim < minSim) continue;

    const score = Math.min(1.11, bestSim + (exactYear ? 0.08 : nearYear ? 0.02 : 0) + (candType === String(target.mediaType || '').toUpperCase() ? 0.03 : 0));
    scored.push({ rawId, title: cand.title || cand.name || target.title, releaseYear: candYear, score, exactTitle, exactYear });
  }

  if (scored.length === 0) return null;
  scored.sort((a, b) => b.score - a.score);
  const unique = [];
  const seen = new Set();
  for (const s of scored) {
    if (!seen.has(s.rawId)) {
      seen.add(s.rawId);
      unique.push(s);
    }
  }
  const top = unique[0];
  if (unique.length >= 2) {
    const second = unique[1];
    const topUniqueExact = top.exactTitle && top.exactYear && !(second.exactTitle && second.exactYear);
    if (!topUniqueExact && (top.score - second.score) < 0.06) {
      return null;
    }
  }
  return top;
}

export class MovieBoxCloudPlaybackService {
  constructor({ db = null, movieboxBaseUrl = '', movieboxAuthToken = '', fetchImpl = fetch } = {}) {
    this.db = db;
    this.baseUrl = String(movieboxBaseUrl || '').trim().replace(/\/+$/, '');
    this.authToken = String(movieboxAuthToken || '').trim();
    this.fetchImpl = fetchImpl;
  }

  get isConfigured() {
    return this.baseUrl.length > 0;
  }

  headers() {
    const h = { Accept: 'application/json' };
    if (this.authToken) {
      h.Authorization = this.authToken.toLowerCase().startsWith('bearer ')
        ? this.authToken
        : `Bearer ${this.authToken}`;
    }
    return h;
  }

  async getJson(path) {
    const resp = await this.fetchImpl(`${this.baseUrl}${path}`, {
      method: 'GET',
      headers: this.headers()
    });
    const text = await resp.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { data = null; }
    return { status: resp.status, ok: resp.ok, data, text };
  }

  async lookupStoredMovieBoxId(mediaId) {
    if (!this.db || !mediaId) return '';
    try {
      const safeId = String(mediaId).replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 128);
      const snap = await this.db.collection('media').doc(safeId).get();
      if (!snap.exists) return '';
      return sanitizeMovieBoxId(snap.get('movieboxId'));
    } catch {
      return '';
    }
  }

  async persistStableMovieBoxId(mediaId, mediaType, movieboxId) {
    if (!this.db || !mediaId || !movieboxId) return;
    try {
      const safeId = String(mediaId).replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 128);
      const mediaRef = this.db.collection('media').doc(safeId);
      const snap = await mediaRef.get();
      if (snap.exists) {
        await mediaRef.update({ movieboxId, updatedAt: new Date() });
      }
      const key = `MOVIEBOX_${String(mediaType || 'MOVIE').toUpperCase()}_${movieboxId}`.replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 128);
      await this.db.collection('external_ids').doc(key).set({
        mediaId: safeId,
        provider: 'MOVIEBOX',
        externalId: movieboxId,
        mediaType: String(mediaType || 'MOVIE').toUpperCase(),
        updatedAt: new Date()
      }, { merge: true });
    } catch {
      // Non-fatal cache write failure
    }
  }

  async searchMovieBox(query) {
    const encoded = encodeURIComponent(query);
    for (const param of ['q', 'keyword', 'query']) {
      const resp = await this.getJson(`/search?${param}=${encoded}`);
      if (resp.ok && resp.data) {
        const list = Array.isArray(resp.data)
          ? resp.data
          : resp.data.items || resp.data.results || resp.data.data?.items || resp.data.data?.list || [];
        return Array.isArray(list) ? list : [];
      }
      if (resp.status !== 400 && resp.status !== 422) break;
    }
    return [];
  }

  async resolveMovieBoxStreams(movieboxId, season = 0, episode = 0, langSubjectId = '') {
    const targetId = sanitizeMovieBoxId(langSubjectId) || sanitizeMovieBoxId(movieboxId);
    if (!targetId) {
      return { state: 'NO_MOVIEBOX_MATCH', message: 'Invalid MovieBox subject ID.' };
    }

    const qParts = [];
    if (season > 0) qParts.push(`se=${season}`, `season=${season}`);
    if (episode > 0) qParts.push(`ep=${episode}`, `episode=${episode}`);
    const query = qParts.length > 0 ? `?${qParts.join('&')}` : '';

    const endpoints = [
      `/play-info-v2/${encodeURIComponent(targetId)}${query}`,
      `/play-info/${encodeURIComponent(targetId)}${query}`,
      `/stream/${encodeURIComponent(targetId)}${query}`
    ];

    let winning = null;
    for (const ep of endpoints) {
      const resp = await this.getJson(ep);
      if (resp.status === 401 || resp.status === 403) {
        return { state: 'AUTHENTICATION_REQUIRED', message: 'MovieBox playback endpoint requires authentication.' };
      }
      if (resp.ok && resp.data) {
        winning = resp.data;
        break;
      }
    }

    if (!winning) {
      return { state: 'NO_STREAM_FOUND', message: 'No active stream found on MovieBox for this title/episode.' };
    }

    const root = winning.data || winning;
    const rawStreams = root.streams || root.sources || root.list || root.downloads || [];
    const streams = (Array.isArray(rawStreams) ? rawStreams : [])
      .map((s) => ({
        url: String(s.url || s.playUrl || s.streamUrl || s.src || '').trim(),
        quality: String(s.quality || s.resolution || s.resolutions || s.label || 'Auto'),
        format: String(s.format || s.mimeType || ''),
        size: String(s.sizeLabel || s.size || ''),
        headers: s.headers && typeof s.headers === 'object' ? s.headers : {},
        id: String(s.id || s.streamId || '')
      }))
      .filter((s) => Boolean(s.url));

    if (streams.length === 0) {
      return { state: 'NO_STREAM_FOUND', message: 'MovieBox returned zero playable stream URLs.' };
    }

    // Fetch subtitles best-effort
    let subtitles = Array.isArray(root.subtitles || root.captions) ? (root.subtitles || root.captions) : [];
    const subResp = await this.getJson(`/subtitles/${encodeURIComponent(targetId)}${query}`).catch(() => null);
    if (subResp?.ok && subResp.data) {
      const extra = Array.isArray(subResp.data)
        ? subResp.data
        : subResp.data.subtitles || subResp.data.captions || subResp.data.data?.captions || [];
      if (Array.isArray(extra)) subtitles = [...subtitles, ...extra];
    }

    return {
      state: 'AVAILABLE',
      movieboxSubjectId: targetId,
      streams,
      subtitles
    };
  }

  async checkAvailability({ mediaId, title, originalTitle, releaseYear, releaseDate, status, mediaType, movieboxIdHint }) {
    if (isUnreleased({ releaseDate, releaseYear, status })) {
      return {
        state: 'NOT_RELEASED',
        canonicalMediaId: mediaId,
        releaseDateLabel: releaseDate || releaseYear || 'TBA',
        message: `Coming Soon — Releases ${releaseDate || releaseYear || 'TBA'}`,
        detailHint: 'This title has not been released yet.'
      };
    }

    if (!this.isConfigured) {
      return {
        state: 'PROVIDER_UNAVAILABLE',
        canonicalMediaId: mediaId,
        message: 'Cloud Playback API has no upstream MOVIEBOX_BASE_URL configured.',
        detailHint: 'Configure MOVIEBOX_BASE_URL on your Cloud Run service or connect a direct FastAPI URL in the Server tab.'
      };
    }

    let mbId = sanitizeMovieBoxId(movieboxIdHint) || await this.lookupStoredMovieBoxId(mediaId);
    let matchedTitle = title || '';

    if (!mbId) {
      const queries = [title, originalTitle].filter((q, idx, arr) => Boolean(q) && arr.indexOf(q) === idx);
      for (const q of queries) {
        const candidates = await this.searchMovieBox(q);
        const match = selectUnambiguousMatch({ title, originalTitle, releaseYear, releaseDate, mediaType }, candidates);
        if (match) {
          mbId = match.rawId;
          matchedTitle = match.title;
          await this.persistStableMovieBoxId(mediaId, mediaType, mbId);
          break;
        }
      }
    }

    if (!mbId) {
      return {
        state: 'NO_MOVIEBOX_MATCH',
        canonicalMediaId: mediaId,
        message: 'Not currently matched in MovieBox catalogue.',
        detailHint: 'No unambiguous title + release year + type match found.'
      };
    }

    const isSeries = String(mediaType || '').toUpperCase() === 'SERIES';
    const probe = await this.resolveMovieBoxStreams(mbId, isSeries ? 1 : 0, isSeries ? 1 : 0);
    if (probe.state !== 'AVAILABLE') {
      return {
        state: probe.state,
        canonicalMediaId: mediaId,
        movieboxSubjectId: mbId,
        matchedTitle,
        message: probe.message
      };
    }

    return {
      state: 'AVAILABLE',
      canonicalMediaId: mediaId,
      movieboxSubjectId: mbId,
      matchedTitle,
      bestQualityLabel: probe.streams[0]?.quality || 'Auto',
      availableQualities: Array.from(new Set(probe.streams.map((s) => s.quality))),
      streams: probe.streams,
      subtitles: probe.subtitles,
      message: 'Ready to watch on MovieBox'
    };
  }
}
