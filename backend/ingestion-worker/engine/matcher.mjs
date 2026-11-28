export const FUZZY_CANDIDATE_THRESHOLD = 0.82;

export function sanitizeId(raw, fallbackPrefix = 'item') {
  const cleaned = String(raw ?? '').trim().replace(/[^a-zA-Z0-9_\-]/g, '_').slice(0, 120);
  return cleaned || `${fallbackPrefix}_${Date.now()}`;
}

export function normalizeTitle(raw) {
  return String(raw ?? '')
    .trim()
    .normalize('NFD')
    .replace(/\p{Diacritic}/gu, '')
    .toLowerCase()
    .replace(/[^a-z0-9\s]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
}

export function extractYear(raw) {
  const match = String(raw ?? '').match(/(19|20)\d{2}/);
  if (!match) return 0;
  const year = Number(match[0]);
  return year >= 1888 && year <= 2100 ? year : 0;
}

export function buildSearchTokens({ title = '', originalTitle = '', alternateTitles = [], genres = [], year = 0 }) {
  const tokens = new Set();
  const texts = [title, originalTitle, ...alternateTitles, ...genres].filter(Boolean);
  for (const t of texts) {
    const norm = normalizeTitle(t);
    if (!norm) continue;
    if (norm.length <= 40) tokens.add(norm);
    for (const word of norm.split(' ')) {
      if (word.length >= 2) {
        tokens.add(word);
        if (word.length >= 4) tokens.add(word.slice(0, 3));
        if (word.length >= 5) tokens.add(word.slice(0, 4));
      }
    }
  }
  if (year > 0) tokens.add(String(year));
  return Array.from(tokens).slice(0, 40);
}

function diceCoefficient(a, b) {
  if (a.length < 2 || b.length < 2) return a === b ? 1 : 0;
  const mapA = new Map();
  for (let i = 0; i < a.length - 1; i++) {
    const bg = a.slice(i, i + 2);
    mapA.set(bg, (mapA.get(bg) || 0) + 1);
  }
  let overlap = 0;
  for (let i = 0; i < b.length - 1; i++) {
    const bg = b.slice(i, i + 2);
    const count = mapA.get(bg) || 0;
    if (count > 0) {
      overlap++;
      mapA.set(bg, count - 1);
    }
  }
  return (2 * overlap) / ((a.length - 1) + (b.length - 1));
}

function normalizedLevenshtein(a, b) {
  const maxLen = Math.max(a.length, b.length);
  if (maxLen === 0) return 1;
  const prev = Array.from({ length: b.length + 1 }, (_, i) => i);
  const curr = new Array(b.length + 1);
  for (let i = 1; i <= a.length; i++) {
    curr[0] = i;
    for (let j = 1; j <= b.length; j++) {
      const cost = a[i - 1] === b[j - 1] ? 0 : 1;
      curr[j] = Math.min(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost);
    }
    for (let j = 0; j <= b.length; j++) prev[j] = curr[j];
  }
  return 1 - prev[b.length] / maxLen;
}

export function similarity(a, b) {
  if (!a || !b) return 0;
  if (a === b) return 1;
  return Math.max(0, Math.min(1, diceCoefficient(a, b) * 0.55 + normalizedLevenshtein(a, b) * 0.45));
}

function compatibleType(a, b) {
  return a === b || a === 'ANIME' || b === 'ANIME';
}

function allNormalizedTitles(rec) {
  const set = new Set();
  if (rec.normalizedTitle) set.add(rec.normalizedTitle);
  if (rec.title) set.add(normalizeTitle(rec.title));
  if (rec.originalTitle) set.add(normalizeTitle(rec.originalTitle));
  for (const alt of rec.alternateTitles || []) {
    const n = normalizeTitle(alt);
    if (n) set.add(n);
  }
  return set;
}

export function findBestMatch(incoming, existingCandidates = []) {
  // Tier 1: Direct provider ID match
  for (const rec of existingCandidates) {
    if (incoming.tmdbId && rec.tmdbId === incoming.tmdbId && compatibleType(incoming.mediaType, rec.mediaType)) {
      return { type: 'EXACT', existing: rec, reason: 'TMDB_ID' };
    }
    if (incoming.anilistId && rec.anilistId === incoming.anilistId) {
      return { type: 'EXACT', existing: rec, reason: 'ANILIST_ID' };
    }
    if (incoming.movieboxId && rec.movieboxId === incoming.movieboxId) {
      return { type: 'EXACT', existing: rec, reason: 'MOVIEBOX_ID' };
    }
  }

  // Tier 2: Shared IMDb ID
  if (incoming.imdbId) {
    const imdbHit = existingCandidates.find(
      (r) => r.imdbId && r.imdbId.toLowerCase() === incoming.imdbId.toLowerCase()
    );
    if (imdbHit) return { type: 'EXACT', existing: imdbHit, reason: 'IMDB_ID' };
  }

  const incomingNorm = normalizeTitle(incoming.title);
  const incomingYear = incoming.releaseYear || extractYear(incoming.releaseDate);
  if (!incomingNorm) return { type: 'NEW' };

  // Tier 3: Exact normalized title + releaseYear + compatible mediaType
  if (incomingYear > 0) {
    const exactHit = existingCandidates.find(
      (r) =>
        compatibleType(incoming.mediaType, r.mediaType) &&
        r.releaseYear === incomingYear &&
        allNormalizedTitles(r).has(incomingNorm)
    );
    if (exactHit) return { type: 'EXACT', existing: exactHit, reason: 'NORMALIZED_TITLE_YEAR' };
  }

  // Tier 4: Fuzzy similarity >= 0.82 -> flag without auto-merging
  let bestRec = null;
  let bestScore = 0;
  for (const rec of existingCandidates) {
    if (!compatibleType(incoming.mediaType, rec.mediaType)) continue;
    if (incomingYear > 0 && rec.releaseYear > 0 && Math.abs(incomingYear - rec.releaseYear) > 1) continue;
    for (const candidateTitle of allNormalizedTitles(rec)) {
      const score = similarity(incomingNorm, candidateTitle);
      if (score > bestScore) {
        bestScore = score;
        bestRec = rec;
      }
    }
  }

  if (bestRec && bestScore >= FUZZY_CANDIDATE_THRESHOLD) {
    return { type: 'FUZZY_DUPLICATE', existing: bestRec, similarityScore: bestScore };
  }

  return { type: 'NEW' };
}

function providerPriority(provider, mediaType) {
  if (mediaType === 'ANIME') {
    return provider === 'ANILIST' ? 30 : provider === 'TMDB' ? 20 : 10;
  }
  return provider === 'TMDB' ? 30 : provider === 'ANILIST' ? 15 : 10;
}

function pickStr(existing, incoming, preferIncoming) {
  const e = String(existing ?? '').trim();
  const i = String(incoming ?? '').trim();
  if (!e) return i;
  if (!i) return e;
  return preferIncoming ? i : e;
}

export function computeCompleteness(record) {
  let score = 0;
  if (record.title) score += 12;
  if ((record.overview || '').length >= 20) score += 14;
  if (record.posterUrl) score += 14;
  if (record.backdropUrl) score += 10;
  if ((record.releaseYear || 0) > 0) score += 8;
  if ((record.genres || []).length > 0) score += 10;
  if ((record.averageRating || 0) > 0) score += 8;
  if (record.originalLanguage) score += 6;
  if ((record.runtimeMinutes || 0) > 0) score += 6;
  if ((record.studios || []).length > 0 || record.country) score += 6;
  if (record.imdbId || record.tmdbId || record.anilistId) score += 6;
  return Math.min(100, Math.max(0, score));
}

export function mergeRecords(existing, incoming) {
  const mediaType = incoming.mediaType === 'ANIME' || existing?.mediaType === 'ANIME'
    ? 'ANIME'
    : (existing?.mediaType || incoming.mediaType || 'MOVIE');

  const preferIncoming = !existing ||
    providerPriority(incoming.primaryProvider, mediaType) >= providerPriority(existing.primaryProvider, mediaType);

  const title = (pickStr(existing?.title, incoming.title, preferIncoming) || 'Untitled').slice(0, 240);
  const originalTitle = pickStr(existing?.originalTitle, incoming.originalTitle, preferIncoming).slice(0, 240);
  const normalizedTitle = (normalizeTitle(title) || 'untitled').slice(0, 240);

  const altSet = new Set([...(existing?.alternateTitles || []), ...(incoming.alternateTitles || [])].filter(Boolean));
  if (existing?.title && existing.title.toLowerCase() !== title.toLowerCase()) altSet.add(existing.title);
  if (incoming.title && incoming.title.toLowerCase() !== title.toLowerCase()) altSet.add(incoming.title);
  const alternateTitles = Array.from(altSet).slice(0, 15);

  const overview = (
    (incoming.overview || '').length > (existing?.overview || '').length + 40
      ? incoming.overview
      : pickStr(existing?.overview, incoming.overview, preferIncoming)
  ).slice(0, 4000);

  const releaseYear = Math.max(0, Math.min(2100, preferIncoming ? (incoming.releaseYear || existing?.releaseYear || 0) : (existing?.releaseYear || incoming.releaseYear || 0)));
  const releaseDate = pickStr(existing?.releaseDate, incoming.releaseDate, preferIncoming).slice(0, 32);
  const originalLanguage = pickStr(existing?.originalLanguage, incoming.originalLanguage, preferIncoming).slice(0, 16);
  const country = pickStr(existing?.country, incoming.country, preferIncoming).slice(0, 80);
  const runtimeMinutes = Math.max(0, Math.min(10000, preferIncoming ? (incoming.runtimeMinutes || existing?.runtimeMinutes || 0) : (existing?.runtimeMinutes || incoming.runtimeMinutes || 0)));
  const status = pickStr(existing?.status, incoming.status, preferIncoming).slice(0, 60);

  const genres = Array.from(new Set([...(existing?.genres || []), ...(incoming.genres || [])].filter(Boolean))).slice(0, 12);
  const studios = Array.from(new Set([...(existing?.studios || []), ...(incoming.studios || [])].filter(Boolean))).slice(0, 12);

  const posterUrl = pickStr(existing?.posterUrl, incoming.posterUrl, preferIncoming).slice(0, 1000);
  const backdropUrl = pickStr(existing?.backdropUrl, incoming.backdropUrl, preferIncoming).slice(0, 1000);

  const tmdbRating = Math.min(10, Math.max(0, Number(incoming.tmdbRating || existing?.tmdbRating || 0)));
  const anilistRating = Math.min(10, Math.max(0, Number(incoming.anilistRating || existing?.anilistRating || 0)));
  const movieboxRating = Math.min(10, Math.max(0, Number(incoming.movieboxRating || existing?.movieboxRating || 0)));
  const nonZeroRatings = [tmdbRating, anilistRating, movieboxRating].filter((r) => r > 0);
  const averageRating = nonZeroRatings.length ? nonZeroRatings.reduce((a, b) => a + b, 0) / nonZeroRatings.length : 0;

  const popularity = Math.max(0, Number(existing?.popularity || 0), Number(incoming.popularity || 0));
  const imdbId = (existing?.imdbId || incoming.imdbId || '').slice(0, 32);
  const tmdbId = (existing?.tmdbId || incoming.tmdbId || '').slice(0, 32);
  const anilistId = (existing?.anilistId || incoming.anilistId || '').slice(0, 32);
  const movieboxId = (existing?.movieboxId || incoming.movieboxId || '').slice(0, 128);
  const category = (incoming.category && incoming.category !== 'ALL' ? incoming.category : existing?.category || 'MOVIES').slice(0, 40);
  const primaryProvider = preferIncoming ? incoming.primaryProvider : (existing?.primaryProvider || incoming.primaryProvider);

  const id = existing?.id || sanitizeId(
    `${primaryProvider.toLowerCase()}_${mediaType.toLowerCase()}_${tmdbId || anilistId || movieboxId || normalizedTitle}`,
    'med'
  );

  const searchTokens = buildSearchTokens({ title, originalTitle, alternateTitles, genres, year: releaseYear });
  const merged = {
    id,
    title,
    originalTitle,
    normalizedTitle,
    alternateTitles,
    searchTokens,
    overview,
    mediaType,
    category,
    releaseDate,
    releaseYear,
    originalLanguage,
    country,
    runtimeMinutes,
    status,
    genres,
    studios,
    posterUrl,
    backdropUrl,
    popularity,
    averageRating,
    tmdbRating,
    anilistRating,
    movieboxRating,
    imdbId,
    tmdbId,
    anilistId,
    movieboxId,
    primaryProvider,
    completenessScore: 0
  };
  merged.completenessScore = computeCompleteness(merged);
  return merged;
}
