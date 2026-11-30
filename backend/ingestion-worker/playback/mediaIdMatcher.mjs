/**
 * Universal Media ID Matcher & Cross-Provider Mapping Store.
 *
 * Strictly isolates provider identifiers:
 * - TMDB IDs, IMDb IDs, AniList IDs, MAL IDs, MovieBox subject IDs, MX Player IDs,
 *   AniFlow IDs, and HiAnime IDs are NEVER cross-submitted directly.
 * - Fuzzy matching is used strictly for candidate scoring and requires unambiguous winner margins.
 * - Confirmed stable provider IDs (NEVER expiring stream URLs) are persisted in Firestore.
 */

const NON_MOVIEBOX_PREFIXES = ['tmdb_', 'anilist_', 'imdb_', 'mal_', 'kitsu_', 'mxplayer_', 'hianime_', 'aniflow_'];
const UNRELEASED_STATUSES = new Set([
  'NOT_YET_RELEASED', 'UPCOMING', 'PLANNED', 'IN PRODUCTION',
  'POST PRODUCTION', 'RUMORED', 'PRE-PRODUCTION', 'ANNOUNCED'
]);

export function sanitizeProviderId(provider, raw) {
  const p = String(provider || '').toUpperCase();
  let clean = String(raw || '').trim();
  if (!clean) return '';
  if (p === 'MOVIEBOX') {
    clean = clean
      .replace(/^moviebox_movie_/i, '')
      .replace(/^moviebox_series_/i, '')
      .replace(/^moviebox_anime_/i, '')
      .trim();
    const lower = clean.toLowerCase();
    if (NON_MOVIEBOX_PREFIXES.some((prefix) => lower.startsWith(prefix))) return '';
  }
  if (!clean || clean.length > 128 || /[\s?<>]/.test(clean)) return '';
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

/**
 * Selects an unambiguous candidate match from a provider's search results.
 * Returns null if no candidate meets the strict title+year+type threshold or if top 2 candidates tie closely.
 */
export function selectUnambiguousMatch(provider, target, candidates) {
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
    const rawId = sanitizeProviderId(provider, cand.externalId || cand.subjectId || cand.id);
    if (!rawId) continue;

    const candType = String(cand.mediaType || 'MOVIE').toUpperCase();
    if (!isTypeCompatible(target.mediaType, candType)) continue;

    // Exact cross-provider ID win (e.g. IMDb or AniList/MAL ID explicitly matched)
    if (
      (target.anilistId && cand.anilistId && String(target.anilistId) === String(cand.anilistId)) ||
      (target.malId && cand.malId && String(target.malId) === String(cand.malId)) ||
      (target.imdbId && cand.imdbId && String(target.imdbId).toLowerCase() === String(cand.imdbId).toLowerCase())
    ) {
      return {
        externalId: rawId,
        title: cand.title || target.title,
        releaseYear: extractYear(cand.releaseYear || cand.releaseDate),
        mediaType: candType,
        score: 1.0,
        reason: 'EXACT_CROSS_PROVIDER_ID',
        raw: cand
      };
    }

    const candTitles = Array.from(new Set(
      [cand.title, cand.name, cand.originalTitle, ...(cand.alternateTitles || [])]
        .map(normalizeTitle)
        .filter(Boolean)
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

    const score = Math.min(
      1.11,
      bestSim +
        (exactYear ? 0.08 : nearYear ? 0.02 : 0) +
        (candType === String(target.mediaType || '').toUpperCase() ? 0.03 : 0)
    );
    scored.push({
      externalId: rawId,
      title: cand.title || cand.name || target.title,
      releaseYear: candYear,
      mediaType: candType,
      score,
      exactTitle,
      exactYear,
      reason: exactTitle && exactYear ? 'EXACT_TITLE_AND_YEAR' : 'HIGH_SIMILARITY_MATCH',
      raw: cand
    });
  }

  if (scored.length === 0) return null;
  scored.sort((a, b) => b.score - a.score);
  const unique = [];
  const seen = new Set();
  for (const s of scored) {
    if (!seen.has(s.externalId)) {
      seen.add(s.externalId);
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

export class MediaIdMatcher {
  constructor(db = null) {
    this.db = db;
    this.memoryMappings = new Map(); // canonicalMediaId -> { MOVIEBOX, MXPLAYER, ANILIST, MAL, HIANIME, ... }
  }

  sanitizeDocId(raw) {
    return String(raw || '').replace(/[^A-Za-z0-9_-]/g, '_').slice(0, 128);
  }

  /**
   * Resolves all known external IDs for a canonical mediaId from hints, memory cache, and Firestore.
   */
  async getKnownExternalIds(mediaId, hints = {}) {
    const safeId = this.sanitizeDocId(mediaId);
    const merged = {
      tmdbId: '',
      imdbId: '',
      anilistId: '',
      malId: '',
      movieboxId: '',
      mxplayerId: '',
      hianimeId: '',
      aniworldId: ''
    };

    // Infer canonical prefix IDs cleanly
    if (safeId.startsWith('tmdb_movie_') || safeId.startsWith('tmdb_series_')) {
      merged.tmdbId = safeId.split('_').pop() || '';
    } else if (safeId.startsWith('anilist_anime_')) {
      merged.anilistId = safeId.split('_').pop() || '';
    } else if (safeId.startsWith('moviebox_')) {
      merged.movieboxId = sanitizeProviderId('MOVIEBOX', safeId);
    }

    // Apply in-memory cache
    const cached = this.memoryMappings.get(safeId);
    if (cached) Object.assign(merged, cached);

    // Query Firestore /media/{safeId} and /external_ids where mediaId == safeId
    if (this.db && safeId) {
      try {
        const snap = await this.db.collection('media').doc(safeId).get();
        if (snap.exists) {
          const d = snap.data() || {};
          if (d.tmdbId) merged.tmdbId = String(d.tmdbId);
          if (d.imdbId) merged.imdbId = String(d.imdbId);
          if (d.anilistId) merged.anilistId = String(d.anilistId);
          if (d.movieboxId) merged.movieboxId = sanitizeProviderId('MOVIEBOX', d.movieboxId);
        }
        const extSnap = await this.db.collection('external_ids').where('mediaId', '==', safeId).limit(12).get();
        extSnap.forEach((doc) => {
          const e = doc.data() || {};
          const prov = String(e.provider || '').toUpperCase();
          const val = String(e.externalId || '').trim();
          if (!val) return;
          if (prov === 'MOVIEBOX') merged.movieboxId = sanitizeProviderId('MOVIEBOX', val);
          if (prov === 'MXPLAYER') merged.mxplayerId = val;
          if (prov === 'MAL') merged.malId = val;
          if (prov === 'ANILIST') merged.anilistId = val;
          if (prov === 'HIANIME') merged.hianimeId = val;
          if (prov === 'ANIWORLD') merged.aniworldId = val;
          if (prov === 'IMDB') merged.imdbId = val;
          if (prov === 'TMDB') merged.tmdbId = val;
        });
      } catch {
        // Non-fatal if Firestore is unavailable
      }
    }

    // Apply explicit sanitized caller hints
    if (hints.tmdbId) merged.tmdbId = String(hints.tmdbId).trim();
    if (hints.imdbId) merged.imdbId = String(hints.imdbId).trim();
    if (hints.anilistId) merged.anilistId = String(hints.anilistId).trim();
    if (hints.malId) merged.malId = String(hints.malId).trim();
    if (hints.movieboxId) merged.movieboxId = sanitizeProviderId('MOVIEBOX', hints.movieboxId);
    if (hints.mxplayerId) merged.mxplayerId = sanitizeProviderId('MXPLAYER', hints.mxplayerId);
    if (hints.hianimeId) merged.hianimeId = sanitizeProviderId('HIANIME', hints.hianimeId);
    if (hints.aniworldId) merged.aniworldId = sanitizeProviderId('ANIWORLD', hints.aniworldId);

    this.memoryMappings.set(safeId, { ...merged });
    return merged;
  }

  /**
   * Persists ONLY stable cross-provider IDs to memory and Firestore (never expiring stream URLs).
   */
  async saveConfirmedMapping(mediaId, mediaType, provider, externalId) {
    const safeId = this.sanitizeDocId(mediaId);
    const prov = String(provider || '').toUpperCase();
    const cleanExternalId = sanitizeProviderId(prov, externalId);
    if (!safeId || !prov || !cleanExternalId) return;

    const current = this.memoryMappings.get(safeId) || {};
    const fieldMap = {
      MOVIEBOX: 'movieboxId',
      MXPLAYER: 'mxplayerId',
      ANILIST: 'anilistId',
      MAL: 'malId',
      HIANIME: 'hianimeId',
      ANIWORLD: 'aniworldId',
      IMDB: 'imdbId',
      TMDB: 'tmdbId'
    };
    if (fieldMap[prov]) {
      current[fieldMap[prov]] = cleanExternalId;
      this.memoryMappings.set(safeId, current);
    }

    if (!this.db) return;
    try {
      const safeType = String(mediaType || 'MOVIE').toUpperCase();
      if (prov === 'MOVIEBOX') {
        const mediaRef = this.db.collection('media').doc(safeId);
        const snap = await mediaRef.get();
        if (snap.exists) {
          await mediaRef.update({ movieboxId: cleanExternalId, updatedAt: new Date() });
        }
      }
      const lookupKey = this.sanitizeDocId(`${prov}_${safeType}_${cleanExternalId}`);
      await this.db.collection('external_ids').doc(lookupKey).set({
        mediaId: safeId,
        provider: prov,
        externalId: cleanExternalId,
        mediaType: safeType,
        updatedAt: new Date()
      }, { merge: true });
    } catch {
      // Non-fatal persistence failure
    }
  }
}
