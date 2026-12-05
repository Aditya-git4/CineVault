/**
 * CineVault Unified Backend Catalogue Service.
 *
 * Exposes structured, cached, rate-limit-friendly public metadata endpoints backed by:
 * - TMDB v3 (Movies & TV Series: trending, popular, now_playing, airing_today, on_the_air,
 *   top_rated, genres, search, full details, credits, official trailers, seasons & episodes).
 *   TMDB credentials remain strictly server-side (`process.env.TMDB_READ_TOKEN` / `TMDB_API_KEY`).
 * - AniList GraphQL + Jikan v4 (Anime: trending, popular, seasonal, upcoming, top_rated,
 *   search, details, characters/staff, sequel/season relations, trailers, MAL ID cross-mapping).
 *   Strictly filters `format_in: [TV, TV_SHORT, MOVIE, SPECIAL, OVA, ONA]` so games, manga,
 *   and promotional music videos never pollute the Anime catalogue.
 */

const TMDB_BASE = 'https://api.themoviedb.org/3';
const ANILIST_URL = 'https://graphql.anilist.co';

export const ALLOWED_ANIME_FORMATS = Object.freeze(['TV', 'TV_SHORT', 'MOVIE', 'SPECIAL', 'OVA', 'ONA']);
const ALLOWED_ANIME_FORMAT_SET = new Set(ALLOWED_ANIME_FORMATS);

const MOVIE_GENRES = [
  { id: 28, name: 'Action' }, { id: 12, name: 'Adventure' }, { id: 16, name: 'Animation' },
  { id: 35, name: 'Comedy' }, { id: 80, name: 'Crime' }, { id: 99, name: 'Documentary' },
  { id: 18, name: 'Drama' }, { id: 10751, name: 'Family' }, { id: 14, name: 'Fantasy' },
  { id: 36, name: 'History' }, { id: 27, name: 'Horror' }, { id: 10402, name: 'Music' },
  { id: 9648, name: 'Mystery' }, { id: 10749, name: 'Romance' }, { id: 878, name: 'Sci-Fi' },
  { id: 53, name: 'Thriller' }, { id: 10752, name: 'War' }, { id: 37, name: 'Western' }
];

const TV_GENRES = [
  { id: 10759, name: 'Action & Adventure' }, { id: 16, name: 'Animation' }, { id: 35, name: 'Comedy' },
  { id: 80, name: 'Crime' }, { id: 99, name: 'Documentary' }, { id: 18, name: 'Drama' },
  { id: 10751, name: 'Family' }, { id: 10762, name: 'Kids' }, { id: 9648, name: 'Mystery' },
  { id: 10764, name: 'Reality' }, { id: 10765, name: 'Sci-Fi & Fantasy' }, { id: 10768, name: 'War & Politics' },
  { id: 37, name: 'Western' }
];

const GENRE_ID_TO_NAME = Object.fromEntries([
  ...MOVIE_GENRES.map((g) => [g.id, g.name]),
  ...TV_GENRES.map((g) => [g.id, g.name]),
  [10770, 'TV Movie']
]);

const ANILIST_SUMMARY_FIELDS = `
  id
  idMal
  title { romaji english native }
  format
  status
  description(asHtml: false)
  startDate { year month day }
  season
  seasonYear
  episodes
  nextAiringEpisode { episode airingAt timeUntilAiring }
  duration
  countryOfOrigin
  genres
  averageScore
  popularity
  coverImage { extraLarge large }
  bannerImage
  trailer { id site thumbnail }
  studios(isMain: true) { nodes { name } }
`;

const ANILIST_DISCOVER_QUERY = `
query ($page: Int, $perPage: Int, $sort: [MediaSort], $genre: String, $seasonYear: Int, $season: MediaSeason, $status: MediaStatus) {
  Page(page: $page, perPage: $perPage) {
    pageInfo { currentPage lastPage hasNextPage }
    media(
      type: ANIME,
      format_in: [TV, TV_SHORT, MOVIE, SPECIAL, OVA, ONA],
      isAdult: false,
      sort: $sort,
      genre: $genre,
      seasonYear: $seasonYear,
      season: $season,
      status: $status
    ) {
      ${ANILIST_SUMMARY_FIELDS}
    }
  }
}
`;

const ANILIST_SEARCH_QUERY = `
query ($search: String, $page: Int, $perPage: Int, $genre: String, $seasonYear: Int) {
  Page(page: $page, perPage: $perPage) {
    pageInfo { currentPage lastPage hasNextPage }
    media(
      type: ANIME,
      format_in: [TV, TV_SHORT, MOVIE, SPECIAL, OVA, ONA],
      isAdult: false,
      search: $search,
      sort: [SEARCH_MATCH, POPULARITY_DESC],
      genre: $genre,
      seasonYear: $seasonYear
    ) {
      ${ANILIST_SUMMARY_FIELDS}
    }
  }
}
`;

const ANILIST_DETAIL_QUERY = `
query ($id: Int) {
  Media(id: $id, type: ANIME) {
    ${ANILIST_SUMMARY_FIELDS}
    characters(sort: [ROLE, RELEVANCE], perPage: 12) {
      edges {
        role
        node { name { full } image { medium } }
        voiceActors(language: JAPANESE, sort: RELEVANCE) { name { full } }
        dubActors: voiceActors(language: ENGLISH, sort: RELEVANCE) { name { full } }
      }
    }
    staff(sort: RELEVANCE, perPage: 8) {
      edges {
        role
        node { name { full } image { medium } }
      }
    }
    relations {
      edges {
        relationType(version: 2)
        node {
          type
          ${ANILIST_SUMMARY_FIELDS}
        }
      }
    }
    recommendations(sort: RATING_DESC, perPage: 12) {
      nodes {
        mediaRecommendation {
          type
          ${ANILIST_SUMMARY_FIELDS}
        }
      }
    }
  }
}
`;

function tmdbImage(path, size = 'w500') {
  const clean = String(path || '').trim();
  if (!clean || clean === 'null') return '';
  return clean.startsWith('http') ? clean : `https://image.tmdb.org/t/p/${size}${clean}`;
}

function cleanHtml(raw) {
  return String(raw ?? '')
    .replace(/<br\s*\/?>/gi, '\n')
    .replace(/<[^>]+>/g, '')
    .replace(/&quot;/g, '"')
    .replace(/&amp;/g, '&')
    .replace(/&#39;/g, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
}

function extractTrailer(videos = []) {
  if (!Array.isArray(videos)) return { trailerUrl: '', trailerTitle: '' };
  const youtube = videos.filter((v) => String(v?.site || '').toLowerCase() === 'youtube' && v?.key);
  const preferred = youtube.find((v) => v.type === 'Trailer' && v.official)
    || youtube.find((v) => v.type === 'Trailer')
    || youtube.find((v) => v.type === 'Teaser')
    || youtube[0];
  if (!preferred) return { trailerUrl: '', trailerTitle: '' };
  const key = String(preferred.key).replace(/[^A-Za-z0-9_-]/g, '');
  if (!key) return { trailerUrl: '', trailerTitle: '' };
  return {
    trailerUrl: `https://www.youtube.com/watch?v=${key}`,
    trailerTitle: String(preferred.name || 'Official Trailer').trim()
  };
}

function extractAniListTrailer(trailer) {
  if (!trailer || !trailer.id) return { trailerUrl: '', trailerTitle: '' };
  const site = String(trailer.site || '').toLowerCase();
  const safeId = String(trailer.id).replace(/[^A-Za-z0-9_-]/g, '');
  if (!safeId) return { trailerUrl: '', trailerTitle: '' };
  if (site === 'youtube') {
    return { trailerUrl: `https://www.youtube.com/watch?v=${safeId}`, trailerTitle: 'Official Anime Trailer' };
  }
  if (site === 'dailymotion') {
    return { trailerUrl: `https://www.dailymotion.com/video/${safeId}`, trailerTitle: 'Official Anime Trailer' };
  }
  return { trailerUrl: '', trailerTitle: '' };
}

function currentAnimeSeason(now = new Date()) {
  const month = now.getUTCMonth() + 1;
  const year = now.getUTCFullYear();
  if (month <= 3) return { season: 'WINTER', year };
  if (month <= 6) return { season: 'SPRING', year };
  if (month <= 9) return { season: 'SUMMER', year };
  return { season: 'FALL', year };
}

function genreNameToTmdbId(name, isTv = false) {
  const clean = String(name || '').trim();
  if (!clean) return '';
  if (/^\d+$/.test(clean)) return clean;
  const lower = clean.toLowerCase();
  if (isTv && lower === 'action') return '10759';
  if (isTv && (lower === 'sci-fi' || lower === 'fantasy')) return '10765';
  const list = isTv ? TV_GENRES : MOVIE_GENRES;
  const exact = list.find((g) => g.name.toLowerCase() === lower);
  if (exact) return String(exact.id);
  const partial = list.find((g) => g.name.toLowerCase().includes(lower));
  return partial ? String(partial.id) : '';
}

function durationLabelFromMinutes(runtime, episodes = 0) {
  const mins = Number(runtime) || 0;
  const eps = Number(episodes) || 0;
  if (eps > 1 && mins > 0) return `${eps} eps • ${mins}m`;
  if (mins >= 60) return `${Math.floor(mins / 60)}h ${mins % 60}m`;
  if (mins > 0) return `${mins}m`;
  if (eps > 0) return `${eps} eps`;
  return '';
}

export class CatalogueService {
  constructor({
    env = process.env,
    fetchImpl = fetch,
    jikanBaseUrl = 'https://api.jikan.moe/v4',
    cacheTtlMs = 5 * 60 * 1000,
    timeoutMs = 9000
  } = {}) {
    this.env = env;
    this.fetchImpl = fetchImpl;
    this.jikanBaseUrl = String(jikanBaseUrl || 'https://api.jikan.moe/v4').trim().replace(/\/+$/, '');
    this.cacheTtlMs = cacheTtlMs;
    this.timeoutMs = timeoutMs;
    this.cache = new Map();
  }

  getTmdbAuth() {
    const readToken = String(this.env.TMDB_READ_TOKEN || '').trim().replace(/^Bearer\s+/i, '');
    const apiKey = String(this.env.TMDB_API_KEY || '').trim();
    const hasReadToken = Boolean(readToken && !/^YOUR_TMDB_/i.test(readToken));
    const hasApiKey = Boolean(apiKey && !/^YOUR_TMDB_/i.test(apiKey));
    if (!hasReadToken && !hasApiKey) return null;
    const useBearer = hasReadToken || (apiKey.startsWith('eyJ') && apiKey.split('.').length >= 3);
    return useBearer
      ? { type: 'bearer', token: hasReadToken ? readToken : apiKey }
      : { type: 'apiKey', key: apiKey };
  }

  get isTmdbConfigured() {
    return this.getTmdbAuth() !== null;
  }

  async cached(key, loader) {
    const now = Date.now();
    const entry = this.cache.get(key);
    if (entry && entry.expiresAt > now) {
      return entry.value;
    }
    const value = await loader();
    if (this.cache.size > 400) {
      const firstKey = this.cache.keys().next().value;
      if (firstKey) this.cache.delete(firstKey);
    }
    this.cache.set(key, { value, expiresAt: now + this.cacheTtlMs });
    return value;
  }

  async fetchJson(url, options = {}) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.timeoutMs);
    try {
      const resp = await this.fetchImpl(url, { ...options, signal: controller.signal });
      if (!resp.ok) {
        const err = new Error(`Upstream HTTP ${resp.status}`);
        err.status = resp.status;
        throw err;
      }
      return await resp.json();
    } finally {
      clearTimeout(timer);
    }
  }

  async tmdbGet(path, params = {}) {
    const auth = this.getTmdbAuth();
    if (!auth) {
      const err = new Error('TMDB metadata credentials are not configured on this server.');
      err.code = 'TMDB_NOT_CONFIGURED';
      throw err;
    }
    const url = new URL(`${TMDB_BASE}${path}`);
    url.searchParams.set('language', 'en-US');
    url.searchParams.set('include_adult', 'false');
    for (const [k, v] of Object.entries(params)) {
      if (v !== undefined && v !== null && String(v).trim() !== '') {
        url.searchParams.set(k, String(v).trim());
      }
    }
    const headers = { Accept: 'application/json' };
    if (auth.type === 'bearer') {
      headers.Authorization = `Bearer ${auth.token}`;
    } else {
      url.searchParams.set('api_key', auth.key);
    }
    return this.fetchJson(url.toString(), { method: 'GET', headers });
  }

  async anilistPost(query, variables = {}) {
    const json = await this.fetchJson(ANILIST_URL, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
      body: JSON.stringify({ query, variables })
    });
    if (Array.isArray(json?.errors) && json.errors.length > 0) {
      throw new Error(json.errors[0]?.message || 'AniList GraphQL error');
    }
    return json;
  }

  // --- Normalization Helpers ---

  normalizeTmdbItem(raw, { isTv = false, categoryHint = 'ALL' } = {}) {
    if (!raw || !raw.id) return null;
    if (raw.media_type === 'person') return null;

    const resolvedIsTv = raw.media_type === 'tv'
      ? true
      : raw.media_type === 'movie'
        ? false
        : isTv;

    const idStr = String(raw.id);
    const title = String(resolvedIsTv ? (raw.name || raw.title || '') : (raw.title || raw.name || '')).trim();
    if (!title) return null;

    const originalTitle = String(resolvedIsTv ? (raw.original_name || '') : (raw.original_title || '')).trim();
    const releaseDate = String(resolvedIsTv ? (raw.first_air_date || '') : (raw.release_date || ''));
    const yearMatch = releaseDate.match(/(19|20)\d{2}/);
    const releaseYear = yearMatch ? yearMatch[0] : '';
    const lang = String(raw.original_language || '');

    const genres = Array.isArray(raw.genres)
      ? raw.genres.map((g) => g?.name).filter(Boolean)
      : (Array.isArray(raw.genre_ids) ? raw.genre_ids.map((id) => GENRE_ID_TO_NAME[id]).filter(Boolean) : []);

    const isAnime = categoryHint === 'ANIME' || (resolvedIsTv && lang === 'ja' && genres.includes('Animation'));
    const mediaType = isAnime ? 'ANIME' : (resolvedIsTv ? 'SERIES' : 'MOVIE');
    const category = categoryHint !== 'ALL'
      ? categoryHint
      : isAnime
        ? 'ANIME'
        : genres.includes('Documentary')
          ? 'DOCUMENTARY'
          : genres.includes('Animation')
            ? 'ANIMATION'
            : resolvedIsTv && lang === 'ko'
              ? 'KDRAMA'
              : resolvedIsTv && lang === 'ja'
                ? 'JDRAMA'
                : resolvedIsTv && lang === 'zh'
                  ? 'CDRAMA'
                  : ['hi', 'ta', 'te', 'ml', 'kn'].includes(lang)
                    ? 'BOLLYWOOD'
                    : resolvedIsTv
                      ? 'TV_SERIES'
                      : 'MOVIES';

    const posterUrl = tmdbImage(raw.poster_path, 'w500');
    const backdropUrl = tmdbImage(raw.backdrop_path, 'w780') || posterUrl;
    const rating = Math.min(10, Math.max(0, Number(raw.vote_average) || 0));

    return {
      subjectId: `${resolvedIsTv ? 'tmdb_series' : 'tmdb_movie'}_${idStr}`,
      title,
      originalTitle,
      posterUrl,
      backdropUrl,
      mediaType,
      category,
      releaseDate,
      releaseYear,
      rating,
      popularity: Math.max(0, Number(raw.popularity) || 0),
      genres: genres.slice(0, 8),
      description: String(raw.overview || '').trim(),
      originalLanguage: lang,
      country: '',
      runtimeMinutes: 0,
      status: String(raw.status || ''),
      studios: [],
      alternateTitles: originalTitle && originalTitle.toLowerCase() !== title.toLowerCase() ? [originalTitle] : [],
      primaryProvider: 'TMDB',
      externalIds: { tmdbId: idStr },
      sourceRatings: { tmdb: rating }
    };
  }

  normalizeAniListItem(raw) {
    if (!raw || !raw.id) return null;
    const format = String(raw.format || '').toUpperCase();
    // Strictly reject non-anime formats (MUSIC PVs, MANGA, NOVEL, ONE_SHOT, video game promos)
    if (format && !ALLOWED_ANIME_FORMAT_SET.has(format)) return null;
    if (raw.type && String(raw.type).toUpperCase() !== 'ANIME') return null;

    const idStr = String(raw.id);
    const malId = raw.idMal ? String(raw.idMal) : '';
    const english = String(raw.title?.english || '').trim();
    const romaji = String(raw.title?.romaji || '').trim();
    const native = String(raw.title?.native || '').trim();
    const title = english || romaji || native;
    if (!title) return null;

    const year = Number(raw.seasonYear || raw.startDate?.year || 0);
    const m = Number(raw.startDate?.month || 0);
    const d = Number(raw.startDate?.day || 0);
    const releaseDate = year > 0 && m > 0 && d > 0
      ? `${String(year).padStart(4, '0')}-${String(m).padStart(2, '0')}-${String(d).padStart(2, '0')}`
      : (year > 0 ? String(year) : '');

    const rating = raw.averageScore ? Math.min(10, Math.max(0, Number(raw.averageScore) / 10)) : 0;
    const posterUrl = String(raw.coverImage?.extraLarge || raw.coverImage?.large || '');
    const backdropUrl = String(raw.bannerImage || posterUrl);
    const countryCode = String(raw.countryOfOrigin || 'JP').toUpperCase();
    const alts = Array.from(new Set([english, romaji, native].filter((t) => t && t.toLowerCase() !== title.toLowerCase())));

    return {
      subjectId: `anilist_anime_${idStr}`,
      title,
      originalTitle: native || romaji,
      posterUrl,
      backdropUrl,
      mediaType: 'ANIME',
      category: 'ANIME',
      releaseDate,
      releaseYear: year > 0 ? String(year) : '',
      rating,
      popularity: Math.max(0, Number(raw.popularity) || 0),
      genres: Array.isArray(raw.genres) ? raw.genres.slice(0, 8) : [],
      description: cleanHtml(raw.description),
      qualityBadge: format,
      originalLanguage: countryCode === 'KR' ? 'ko' : countryCode === 'CN' ? 'zh' : 'ja',
      country: countryCode === 'JP' ? 'Japan' : countryCode === 'KR' ? 'South Korea' : countryCode === 'CN' ? 'China' : countryCode,
      runtimeMinutes: Math.max(0, Number(raw.duration) || 0),
      status: String(raw.status || ''),
      studios: (raw.studios?.nodes || []).map((n) => n?.name).filter(Boolean).slice(0, 6),
      alternateTitles: alts,
      primaryProvider: 'ANILIST',
      externalIds: { anilistId: idStr, malId },
      sourceRatings: { anilist: rating }
    };
  }

  // --- Phase 2: Movies (TMDB) ---

  async listMovies({ feed = 'popular', genre = '', year = '', language = '', page = 1 } = {}) {
    const safePage = Math.max(1, Math.min(50, Number(page) || 1));
    const safeFeed = String(feed || 'popular').toLowerCase();
    const key = `movies:${safeFeed}:${genre}:${year}:${language}:${safePage}`;

    return this.cached(key, async () => {
      const hasFilters = Boolean(genre || year || language);
      let path = '/movie/popular';
      const params = { page: safePage };

      if (!hasFilters) {
        if (safeFeed === 'trending') path = '/trending/movie/week';
        else if (safeFeed === 'now_playing' || safeFeed === 'latest') path = '/movie/now_playing';
        else if (safeFeed === 'top_rated') path = '/movie/top_rated';
        else if (safeFeed === 'upcoming') path = '/movie/upcoming';
        else path = '/movie/popular';
      } else {
        path = '/discover/movie';
        params.sort_by = safeFeed === 'top_rated'
          ? 'vote_average.desc'
          : safeFeed === 'latest' || safeFeed === 'now_playing'
            ? 'primary_release_date.desc'
            : 'popularity.desc';
        if (safeFeed === 'top_rated') params['vote_count.gte'] = '150';
        const gid = genreNameToTmdbId(genre, false);
        if (gid) params.with_genres = gid;
        if (/^\d{4}$/.test(String(year))) params.primary_release_year = String(year);
        if (language) params.with_original_language = String(language).toLowerCase();
      }

      const json = await this.tmdbGet(path, params);
      const items = (json?.results || [])
        .map((r) => this.normalizeTmdbItem(r, { isTv: false, categoryHint: language === 'hi' ? 'BOLLYWOOD' : 'MOVIES' }))
        .filter(Boolean);
      const totalPages = Math.max(safePage, Number(json?.total_pages) || safePage);
      return {
        items,
        page: safePage,
        totalPages,
        hasNextPage: safePage < totalPages,
        sourceLabel: 'TMDB'
      };
    });
  }

  getMovieGenres() {
    return MOVIE_GENRES;
  }

  async getMovieDetail(tmdbId) {
    const cleanId = String(tmdbId || '').replace(/^tmdb_movie_/, '').trim();
    if (!/^\d{1,12}$/.test(cleanId)) throw new Error('Invalid TMDB movie ID');

    return this.cached(`movie_detail:${cleanId}`, async () => {
      const json = await this.tmdbGet(`/movie/${cleanId}`, {
        append_to_response: 'credits,videos,images,external_ids,recommendations',
        include_image_language: 'en,null'
      });
      const base = this.normalizeTmdbItem(json, { isTv: false, categoryHint: 'MOVIES' });
      if (!base) throw new Error('Movie detail not found');

      const runtime = Math.max(0, Number(json.runtime) || 0);
      const imdbId = String(json.imdb_id || json.external_ids?.imdb_id || '');
      const countries = (json.production_countries || []).map((c) => c?.name).filter(Boolean);
      const studios = (json.production_companies || []).map((c) => c?.name).filter(Boolean).slice(0, 6);
      const { trailerUrl, trailerTitle } = extractTrailer(json.videos?.results);

      const credits = [];
      const cast = [];
      for (const c of (json.credits?.cast || []).slice(0, 16)) {
        if (!c?.name) continue;
        credits.push({
          name: c.name,
          role: 'CAST',
          characterOrJob: String(c.character || ''),
          profileUrl: tmdbImage(c.profile_path, 'w185'),
          provider: 'TMDB'
        });
        cast.push(c.name);
      }
      for (const c of (json.credits?.crew || [])) {
        if (!['Director', 'Writer', 'Screenplay', 'Producer'].includes(c?.job) || !c?.name) continue;
        credits.push({
          name: c.name,
          role: 'CREW',
          characterOrJob: c.job,
          profileUrl: tmdbImage(c.profile_path, 'w185'),
          provider: 'TMDB'
        });
        if (credits.length >= 24) break;
      }

      const images = [
        ...(json.images?.backdrops || []).slice(0, 6).map((i) => ({
          imageType: 'BACKDROP',
          url: tmdbImage(i.file_path, 'w780'),
          provider: 'TMDB',
          aspectRatio: 1.78
        })),
        ...(json.images?.posters || []).slice(0, 6).map((i) => ({
          imageType: 'POSTER',
          url: tmdbImage(i.file_path, 'w500'),
          provider: 'TMDB',
          aspectRatio: 0.67
        }))
      ].filter((i) => i.url);

      const related = (json.recommendations?.results || [])
        .slice(0, 12)
        .map((r) => this.normalizeTmdbItem(r, { isTv: false, categoryHint: 'MOVIES' }))
        .filter(Boolean);

      const updatedItem = {
        ...base,
        runtimeMinutes: runtime,
        country: countries[0] || '',
        studios,
        status: String(json.status || ''),
        externalIds: { ...base.externalIds, imdbId }
      };

      return {
        item: updatedItem,
        durationLabel: durationLabelFromMinutes(runtime),
        country: updatedItem.country,
        cast: cast.slice(0, 12),
        credits,
        images,
        seasons: [],
        related,
        relatedSeasons: [],
        studios,
        status: updatedItem.status,
        originalTitle: updatedItem.originalTitle,
        originalLanguage: updatedItem.originalLanguage,
        sourceRatings: updatedItem.sourceRatings,
        externalIds: updatedItem.externalIds,
        trailerUrl,
        trailerTitle
      };
    });
  }

  // --- Phase 3: TV Series (Dedicated TMDB TV Endpoints) ---

  async listTvSeries({ feed = 'popular', genre = '', year = '', language = '', originCountry = '', excludeGenres = '', page = 1 } = {}) {
    const safePage = Math.max(1, Math.min(50, Number(page) || 1));
    const safeFeed = String(feed || 'popular').toLowerCase();
    const key = `tv:${safeFeed}:${genre}:${year}:${language}:${originCountry}:${excludeGenres}:${safePage}`;

    return this.cached(key, async () => {
      const hasFilters = Boolean(genre || year || language || originCountry || excludeGenres);
      let path = '/tv/popular';
      const params = { page: safePage };

      if (!hasFilters) {
        if (safeFeed === 'trending') path = '/trending/tv/week';
        else if (safeFeed === 'airing_today') path = '/tv/airing_today';
        else if (safeFeed === 'on_the_air' || safeFeed === 'currently_airing') path = '/tv/on_the_air';
        else if (safeFeed === 'top_rated') path = '/tv/top_rated';
        else path = '/tv/popular';
      } else {
        path = '/discover/tv';
        params.sort_by = safeFeed === 'top_rated'
          ? 'vote_average.desc'
          : safeFeed === 'newest'
            ? 'first_air_date.desc'
            : 'popularity.desc';
        if (safeFeed === 'top_rated') params['vote_count.gte'] = '120';
        const gid = genreNameToTmdbId(genre, true);
        if (gid) params.with_genres = gid;
        if (/^\d{4}$/.test(String(year))) params.first_air_date_year = String(year);
        if (language) params.with_original_language = String(language).toLowerCase();
        if (originCountry) params.with_origin_country = String(originCountry).toUpperCase();
        if (excludeGenres) params.without_genres = String(excludeGenres);
      }

      const categoryHint = originCountry === 'KR'
        ? 'KDRAMA'
        : originCountry === 'JP'
          ? 'JDRAMA'
          : originCountry === 'CN'
            ? 'CDRAMA'
            : 'TV_SERIES';

      const json = await this.tmdbGet(path, params);
      const items = (json?.results || [])
        .map((r) => this.normalizeTmdbItem(r, { isTv: true, categoryHint }))
        .filter(Boolean);
      const totalPages = Math.max(safePage, Number(json?.total_pages) || safePage);
      return {
        items,
        page: safePage,
        totalPages,
        hasNextPage: safePage < totalPages,
        sourceLabel: 'TMDB'
      };
    });
  }

  getTvGenres() {
    return TV_GENRES;
  }

  async getTvSeasonEpisodes(tmdbId, seasonNumber) {
    const cleanId = String(tmdbId || '').replace(/^tmdb_(series|anime)_/, '').trim();
    const safeSeason = Math.max(1, Math.min(999, Number(seasonNumber) || 1));
    if (!/^\d{1,12}$/.test(cleanId)) throw new Error('Invalid TMDB TV ID');

    return this.cached(`tv_season:${cleanId}:${safeSeason}`, async () => {
      const json = await this.tmdbGet(`/tv/${cleanId}/season/${safeSeason}`);
      const episodes = (json?.episodes || []).map((ep, idx) => ({
        seasonNumber: safeSeason,
        episodeNumber: Number(ep.episode_number || idx + 1),
        title: String(ep.name || `Episode ${idx + 1}`).trim(),
        overview: String(ep.overview || '').trim(),
        thumbnailUrl: tmdbImage(ep.still_path, 'w300'),
        durationMinutes: Math.max(0, Number(ep.runtime) || 0),
        airDate: String(ep.air_date || ''),
        episodeId: ep.id ? String(ep.id) : ''
      }));
      return {
        seasonNumber: safeSeason,
        label: String(json?.name || `Season ${safeSeason}`),
        overview: String(json?.overview || ''),
        posterUrl: tmdbImage(json?.poster_path, 'w342'),
        airDate: String(json?.air_date || ''),
        episodes
      };
    });
  }

  async getTvDetail(tmdbId) {
    const cleanId = String(tmdbId || '').replace(/^tmdb_(series|anime)_/, '').trim();
    if (!/^\d{1,12}$/.test(cleanId)) throw new Error('Invalid TMDB TV ID');

    return this.cached(`tv_detail:${cleanId}`, async () => {
      const json = await this.tmdbGet(`/tv/${cleanId}`, {
        append_to_response: 'credits,videos,images,external_ids,recommendations',
        include_image_language: 'en,null'
      });
      const base = this.normalizeTmdbItem(json, { isTv: true, categoryHint: 'TV_SERIES' });
      if (!base) throw new Error('TV series detail not found');

      const runtime = Array.isArray(json.episode_run_time) && json.episode_run_time.length > 0
        ? Math.max(0, Number(json.episode_run_time[0]) || 0)
        : Math.max(0, Number(json.last_episode_to_air?.runtime) || 0);
      const imdbId = String(json.external_ids?.imdb_id || '');
      const countries = (json.production_countries || []).map((c) => c?.name).filter(Boolean);
      const studios = (json.networks || json.production_companies || []).map((c) => c?.name).filter(Boolean).slice(0, 6);
      const { trailerUrl, trailerTitle } = extractTrailer(json.videos?.results);

      const credits = [];
      const cast = [];
      for (const c of (json.credits?.cast || []).slice(0, 16)) {
        if (!c?.name) continue;
        credits.push({
          name: c.name,
          role: 'CAST',
          characterOrJob: String(c.character || ''),
          profileUrl: tmdbImage(c.profile_path, 'w185'),
          provider: 'TMDB'
        });
        cast.push(c.name);
      }
      for (const creator of (json.created_by || []).slice(0, 4)) {
        if (!creator?.name) continue;
        credits.push({
          name: creator.name,
          role: 'CREW',
          characterOrJob: 'Creator',
          profileUrl: tmdbImage(creator.profile_path, 'w185'),
          provider: 'TMDB'
        });
      }

      const images = [
        ...(json.images?.backdrops || []).slice(0, 6).map((i) => ({
          imageType: 'BACKDROP',
          url: tmdbImage(i.file_path, 'w780'),
          provider: 'TMDB',
          aspectRatio: 1.78
        })),
        ...(json.images?.posters || []).slice(0, 6).map((i) => ({
          imageType: 'POSTER',
          url: tmdbImage(i.file_path, 'w500'),
          provider: 'TMDB',
          aspectRatio: 0.67
        }))
      ].filter((i) => i.url);

      const rawSeasons = (json.seasons || []).filter((s) => Number(s?.season_number) > 0);
      const seasons = await Promise.all(
        rawSeasons.map(async (s, idx) => {
          const seNum = Number(s.season_number);
          const epCount = Math.max(0, Number(s.episode_count) || 0);
          if (idx < 3) {
            try {
              const detailed = await this.getTvSeasonEpisodes(cleanId, seNum);
              if (detailed.episodes.length > 0) return detailed;
            } catch {
              // fallback to placeholder summary below
            }
          }
          return {
            seasonNumber: seNum,
            label: String(s.name || `Season ${seNum}`),
            overview: String(s.overview || ''),
            posterUrl: tmdbImage(s.poster_path, 'w342'),
            airDate: String(s.air_date || ''),
            episodes: Array.from({ length: Math.min(epCount, 50) }, (_, i) => ({
              seasonNumber: seNum,
              episodeNumber: i + 1,
              title: `Episode ${i + 1}`,
              overview: '',
              thumbnailUrl: '',
              durationMinutes: runtime,
              airDate: '',
              episodeId: ''
            }))
          };
        })
      );

      const related = (json.recommendations?.results || [])
        .slice(0, 12)
        .map((r) => this.normalizeTmdbItem(r, { isTv: true, categoryHint: 'TV_SERIES' }))
        .filter(Boolean);

      const updatedItem = {
        ...base,
        runtimeMinutes: runtime,
        country: countries[0] || '',
        studios,
        status: String(json.status || ''),
        externalIds: { ...base.externalIds, imdbId }
      };

      return {
        item: updatedItem,
        durationLabel: durationLabelFromMinutes(runtime, Number(json.number_of_episodes) || 0),
        country: updatedItem.country,
        cast: cast.slice(0, 12),
        credits,
        images,
        seasons,
        related,
        relatedSeasons: [],
        studios,
        status: updatedItem.status,
        originalTitle: updatedItem.originalTitle,
        originalLanguage: updatedItem.originalLanguage,
        sourceRatings: updatedItem.sourceRatings,
        externalIds: updatedItem.externalIds,
        trailerUrl,
        trailerTitle
      };
    });
  }

  // --- Phase 4: Anime (AniList + Jikan, strictly excluding games/manga/music) ---

  async listAnime({ feed = 'trending', genre = '', year = '', season = '', page = 1 } = {}) {
    const safePage = Math.max(1, Math.min(50, Number(page) || 1));
    const safeFeed = String(feed || 'trending').toLowerCase();
    const key = `anime:${safeFeed}:${genre}:${year}:${season}:${safePage}`;

    return this.cached(key, async () => {
      const variables = { page: safePage, perPage: 20 };
      if (safeFeed === 'trending') {
        variables.sort = ['TRENDING_DESC', 'POPULARITY_DESC'];
      } else if (safeFeed === 'top_rated' || safeFeed === 'score') {
        variables.sort = ['SCORE_DESC'];
      } else if (safeFeed === 'seasonal') {
        const cur = currentAnimeSeason();
        variables.season = (season || cur.season).toUpperCase();
        variables.seasonYear = Number(year) || cur.year;
        variables.sort = ['POPULARITY_DESC'];
      } else if (safeFeed === 'upcoming') {
        variables.status = 'NOT_YET_RELEASED';
        variables.sort = ['POPULARITY_DESC'];
      } else {
        variables.sort = ['POPULARITY_DESC'];
      }

      if (genre) variables.genre = String(genre).trim();
      if (/^\d{4}$/.test(String(year)) && !variables.seasonYear) {
        variables.seasonYear = Number(year);
      }

      const json = await this.anilistPost(ANILIST_DISCOVER_QUERY, variables);
      const pageObj = json?.data?.Page || {};
      const items = (pageObj.media || []).map((m) => this.normalizeAniListItem(m)).filter(Boolean);
      return {
        items,
        page: safePage,
        totalPages: Math.max(safePage, Number(pageObj.pageInfo?.lastPage) || safePage),
        hasNextPage: Boolean(pageObj.pageInfo?.hasNextPage),
        sourceLabel: 'AniList'
      };
    });
  }

  async getAnimeDetail(anilistId) {
    const cleanId = String(anilistId || '').replace(/^anilist_anime_/, '').trim();
    if (!/^\d{1,12}$/.test(cleanId)) throw new Error('Invalid AniList ID');

    return this.cached(`anime_detail:${cleanId}`, async () => {
      const json = await this.anilistPost(ANILIST_DETAIL_QUERY, { id: Number(cleanId) });
      const m = json?.data?.Media;
      const summary = this.normalizeAniListItem(m);
      if (!summary) throw new Error('Anime detail not found');

      const credits = [];
      const cast = [];
      let hasEnglishDub = false;
      for (const edge of (m.characters?.edges || [])) {
        const charName = String(edge?.node?.name?.full || '').trim();
        if (!charName) continue;
        const jpVa = String(edge?.voiceActors?.[0]?.name?.full || '').trim();
        if (Array.isArray(edge?.dubActors) && edge.dubActors.length > 0) hasEnglishDub = true;
        credits.push({
          name: charName,
          role: 'CHARACTER',
          characterOrJob: jpVa ? `VA: ${jpVa} (${edge.role || 'CHARACTER'})` : String(edge.role || 'CHARACTER'),
          profileUrl: String(edge?.node?.image?.medium || ''),
          provider: 'ANILIST'
        });
        cast.push(jpVa ? `${charName} (${jpVa})` : charName);
      }
      for (const edge of (m.staff?.edges || [])) {
        const name = String(edge?.node?.name?.full || '').trim();
        if (!name) continue;
        credits.push({
          name,
          role: 'STAFF',
          characterOrJob: String(edge.role || 'Staff'),
          profileUrl: String(edge?.node?.image?.medium || ''),
          provider: 'ANILIST'
        });
      }

      // Enrich anime episode titles from Jikan v4 when MAL ID is available (non-fatal)
      // AniList leaves `episodes` null for currently airing shows. The next
      // airing episode number tells us how many have already aired, which is
      // the difference between "Black Clover has no episodes" and a usable
      // season list.
      const nextAiringEpisode = Number(m?.nextAiringEpisode?.episode || 0);
      const airedEpisodes = nextAiringEpisode > 1 ? nextAiringEpisode - 1 : 0;
      const declaredEpisodes = Number(m.episodes || 0);
      const totalEpisodes = declaredEpisodes > 0 ? declaredEpisodes : airedEpisodes;
      const durationMin = Number(m.duration || 0);
      const malId = summary.externalIds?.malId || '';
      let jikanEpisodes = [];
      if (malId && String(m.format || '').toUpperCase() !== 'MOVIE') {
        try {
          const jResp = await this.fetchJson(`${this.jikanBaseUrl}/anime/${encodeURIComponent(malId)}/episodes?page=1`);
          jikanEpisodes = Array.isArray(jResp?.data) ? jResp.data : [];
        } catch {
          jikanEpisodes = [];
        }
      }

      const seasons = [];
      if (String(m.format || '').toUpperCase() !== 'MOVIE' && (totalEpisodes > 0 || jikanEpisodes.length > 0)) {
        const count = Math.min(Math.max(totalEpisodes, jikanEpisodes.length), 100);
        const jikanByNum = new Map(jikanEpisodes.map((e) => [Number(e.mal_id), e]));
        const episodes = Array.from({ length: count }, (_, idx) => {
          const epNum = idx + 1;
          const jEp = jikanByNum.get(epNum);
          return {
            seasonNumber: 1,
            episodeNumber: epNum,
            title: String(jEp?.title || `Episode ${epNum}`).trim(),
            overview: jEp?.filler ? 'Filler episode' : '',
            thumbnailUrl: summary.backdropUrl || summary.posterUrl,
            durationMinutes: durationMin,
            airDate: String(jEp?.aired || '').slice(0, 10),
            episodeId: jEp?.mal_id ? `mal_${malId}_e${epNum}` : ''
          };
        });
        seasons.push({
          seasonNumber: 1,
          label: declaredEpisodes > 100
            ? `Episodes (1–100 of ${declaredEpisodes})`
            : declaredEpisodes > 0
              ? `Episodes (${count})`
              : `Episodes (${count} aired)`,
          overview: '',
          posterUrl: summary.posterUrl,
          airDate: summary.releaseDate,
          episodes
        });
      }

      const relationPriority = new Set(['PREQUEL', 'SEQUEL', 'SIDE_STORY', 'PARENT', 'ALTERNATIVE', 'SUMMARY']);
      const relatedSeasons = (m.relations?.edges || [])
        .filter((e) => relationPriority.has(String(e?.relationType || '').toUpperCase()))
        .map((e) => {
          const item = this.normalizeAniListItem(e?.node);
          if (!item) return null;
          const relLabel = String(e.relationType || '').replace(/_/g, ' ');
          return { ...item, qualityBadge: relLabel };
        })
        .filter(Boolean)
        .slice(0, 12);

      const related = (m.recommendations?.nodes || [])
        .map((n) => this.normalizeAniListItem(n?.mediaRecommendation))
        .filter(Boolean)
        .slice(0, 12);

      const { trailerUrl, trailerTitle } = extractAniListTrailer(m.trailer);
      const images = [
        summary.posterUrl ? { imageType: 'POSTER', url: summary.posterUrl, provider: 'ANILIST', aspectRatio: 0.67 } : null,
        summary.backdropUrl && summary.backdropUrl !== summary.posterUrl
          ? { imageType: 'BACKDROP', url: summary.backdropUrl, provider: 'ANILIST', aspectRatio: 1.78 }
          : null
      ].filter(Boolean);

      return {
        item: summary,
        durationLabel: durationLabelFromMinutes(durationMin, totalEpisodes),
        country: summary.country || 'Japan',
        cast: cast.slice(0, 12),
        credits: credits.slice(0, 24),
        images,
        seasons,
        related,
        relatedSeasons,
        studios: summary.studios,
        status: summary.status,
        originalTitle: summary.originalTitle,
        originalLanguage: summary.originalLanguage,
        sourceRatings: summary.sourceRatings,
        externalIds: summary.externalIds,
        trailerUrl,
        trailerTitle,
        audioAvailabilityHint: hasEnglishDub ? 'Sub & English Dub metadata available' : 'Japanese (Sub) metadata available'
      };
    });
  }

  // --- Unified Search & Home Discovery ---

  async search({ q = '', type = 'ALL', category = 'ALL', genre = '', year = '', language = '', page = 1 } = {}) {
    const query = String(q || '').trim();
    const safePage = Math.max(1, Math.min(20, Number(page) || 1));
    const normType = String(type || 'ALL').toUpperCase();
    const normCategory = String(category || 'ALL').toUpperCase();

    if (!query) {
      // Filter-only browse mode strictly respects Movie / Series / Anime separation!
      if (normType === 'ANIME' || normCategory === 'ANIME') {
        return this.listAnime({ feed: 'popular', genre, year, page: safePage });
      }
      if (normType === 'SERIES' || ['TV_SERIES', 'KDRAMA', 'JDRAMA', 'CDRAMA'].includes(normCategory)) {
        const originCountry = normCategory === 'KDRAMA' ? 'KR' : normCategory === 'JDRAMA' ? 'JP' : normCategory === 'CDRAMA' ? 'CN' : '';
        const lang = language || (normCategory === 'KDRAMA' ? 'ko' : normCategory === 'JDRAMA' ? 'ja' : normCategory === 'CDRAMA' ? 'zh' : '');
        return this.listTvSeries({
          feed: 'popular',
          genre,
          year,
          language: lang,
          originCountry,
          excludeGenres: normCategory === 'JDRAMA' ? '16' : '',
          page: safePage
        });
      }
      const movieLang = language || (normCategory === 'BOLLYWOOD' ? 'hi' : normCategory === 'INTERNATIONAL' ? 'es' : '');
      const movieGenre = genre || (normCategory === 'DOCUMENTARY' ? 'Documentary' : normCategory === 'ANIMATION' ? 'Animation' : '');
      return this.listMovies({ feed: 'popular', genre: movieGenre, year, language: movieLang, page: safePage });
    }

    const key = `search:${query.toLowerCase()}:${normType}:${normCategory}:${genre}:${year}:${language}:${safePage}`;
    return this.cached(key, async () => {
      const wantMovies = this.isTmdbConfigured && normType !== 'SERIES' && normType !== 'ANIME' && normCategory !== 'ANIME' && !['TV_SERIES', 'KDRAMA', 'JDRAMA', 'CDRAMA'].includes(normCategory);
      const wantTv = this.isTmdbConfigured && normType !== 'MOVIE' && normType !== 'ANIME' && normCategory !== 'ANIME' && !['MOVIES', 'BOLLYWOOD'].includes(normCategory);
      const wantAnime = normType === 'ALL' || normType === 'ANIME' || normCategory === 'ANIME';

      const [moviesRes, tvRes, animeRes] = await Promise.all([
        wantMovies
          ? this.tmdbGet('/search/movie', { query, page: safePage, primary_release_year: /^\d{4}$/.test(String(year)) ? String(year) : '' })
              .then((j) => ({
                items: (j?.results || []).map((r) => this.normalizeTmdbItem(r, { isTv: false })).filter(Boolean),
                hasNext: safePage < (Number(j?.total_pages) || 1),
                totalPages: Number(j?.total_pages) || 1
              }))
              .catch(() => null)
          : Promise.resolve(null),
        wantTv
          ? this.tmdbGet('/search/tv', { query, page: safePage, first_air_date_year: /^\d{4}$/.test(String(year)) ? String(year) : '' })
              .then((j) => ({
                items: (j?.results || []).map((r) => this.normalizeTmdbItem(r, { isTv: true })).filter(Boolean),
                hasNext: safePage < (Number(j?.total_pages) || 1),
                totalPages: Number(j?.total_pages) || 1
              }))
              .catch(() => null)
          : Promise.resolve(null),
        wantAnime
          ? this.anilistPost(ANILIST_SEARCH_QUERY, {
              search: query,
              page: safePage,
              perPage: 20,
              ...(genre ? { genre } : {}),
              ...(/^\d{4}$/.test(String(year)) ? { seasonYear: Number(year) } : {})
            })
              .then((j) => {
                const p = j?.data?.Page || {};
                return {
                  items: (p.media || []).map((m) => this.normalizeAniListItem(m)).filter(Boolean),
                  hasNext: Boolean(p.pageInfo?.hasNextPage),
                  totalPages: Number(p.pageInfo?.lastPage) || 1
                };
              })
              .catch(() => null)
          : Promise.resolve(null)
      ]);

      let combined = [
        ...(moviesRes?.items || []),
        ...(tvRes?.items || []),
        ...(animeRes?.items || [])
      ];

      if (normType !== 'ALL') {
        combined = combined.filter((i) => i.mediaType === normType);
      }
      if (genre) {
        const gLower = genre.toLowerCase();
        combined = combined.filter((i) => i.genres.some((g) => g.toLowerCase().includes(gLower)));
      }
      if (/^\d{4}$/.test(String(year))) {
        combined = combined.filter((i) => !i.releaseYear || i.releaseYear === String(year));
      }
      if (language) {
        const lLower = language.toLowerCase();
        combined = combined.filter((i) => !i.originalLanguage || i.originalLanguage.toLowerCase() === lLower);
      }

      // Deduplicate by subjectId and normalized (mediaType + title + year)
      const seen = new Set();
      let suppressed = 0;
      const deduped = [];
      for (const item of combined) {
        const keyNorm = `${item.mediaType}:${item.title.toLowerCase().replace(/[^a-z0-9]/g, '')}:${item.releaseYear}`;
        if (seen.has(item.subjectId) || seen.has(keyNorm)) {
          suppressed += 1;
          continue;
        }
        seen.add(item.subjectId);
        seen.add(keyNorm);
        deduped.push(item);
      }

      deduped.sort((a, b) => (b.popularity - a.popularity) || (b.rating - a.rating));
      const sources = [
        (moviesRes || tvRes) ? 'TMDB' : null,
        animeRes ? 'AniList' : null
      ].filter(Boolean).join(' • ');

      return {
        items: deduped,
        page: safePage,
        totalPages: Math.max(moviesRes?.totalPages || 1, tvRes?.totalPages || 1, animeRes?.totalPages || 1),
        hasNextPage: Boolean(moviesRes?.hasNext || tvRes?.hasNext || animeRes?.hasNext),
        sourceLabel: sources,
        duplicatesSuppressed: suppressed
      };
    });
  }

  async getHomeFeed({ category = 'ALL' } = {}) {
    const normCat = String(category || 'ALL').toUpperCase();
    return this.cached(`home:${normCat}`, async () => {
      const shelves = [];
      const addShelf = (id, title, subtitle, sourceBadge, items) => {
        if (Array.isArray(items) && items.length > 0) {
          shelves.push({ id, title, subtitle, sourceBadge, items });
        }
      };

      const safe = (promise) => promise.catch(() => ({ items: [] }));

      if (normCat === 'ALL') {
        const [
          trendMovies,
          nowPlayingMovies,
          trendTv,
          onAirTv,
          trendAnime,
          seasonalAnime,
          bollywood,
          kdrama,
          topMovies
        ] = await Promise.all([
          this.isTmdbConfigured ? safe(this.listMovies({ feed: 'trending' })) : Promise.resolve({ items: [] }),
          this.isTmdbConfigured ? safe(this.listMovies({ feed: 'now_playing' })) : Promise.resolve({ items: [] }),
          this.isTmdbConfigured ? safe(this.listTvSeries({ feed: 'trending' })) : Promise.resolve({ items: [] }),
          this.isTmdbConfigured ? safe(this.listTvSeries({ feed: 'on_the_air' })) : Promise.resolve({ items: [] }),
          safe(this.listAnime({ feed: 'trending' })),
          safe(this.listAnime({ feed: 'seasonal' })),
          this.isTmdbConfigured ? safe(this.listMovies({ feed: 'popular', language: 'hi' })) : Promise.resolve({ items: [] }),
          this.isTmdbConfigured ? safe(this.listTvSeries({ feed: 'popular', language: 'ko', originCountry: 'KR' })) : Promise.resolve({ items: [] }),
          this.isTmdbConfigured ? safe(this.listMovies({ feed: 'top_rated' })) : Promise.resolve({ items: [] })
        ]);

        addShelf('movies_trending', 'Trending Movies', 'Updated weekly via TMDB', 'TMDB', trendMovies.items);
        addShelf('movies_now_playing', 'Now Playing Movies', 'Latest theatrical releases', 'TMDB', nowPlayingMovies.items);
        addShelf('tv_trending', 'Trending TV Series', 'Popular shows worldwide', 'TMDB', trendTv.items);
        addShelf('tv_on_the_air', 'Currently Airing TV Series', 'New episodes this week', 'TMDB', onAirTv.items);
        addShelf('anime_trending', 'Trending Anime', 'Live via AniList', 'AniList', trendAnime.items);
        addShelf('anime_seasonal', 'Seasonal Anime', 'Airing this season', 'AniList', seasonalAnime.items);
        addShelf('bollywood_popular', 'Bollywood & Indian Cinema', 'Hindi cinema via TMDB', 'TMDB', bollywood.items);
        addShelf('kdrama_popular', 'Korean Dramas', 'K-Drama hits via TMDB', 'TMDB', kdrama.items);
        addShelf('movies_top_rated', 'Top-Rated Movies', 'All-time acclaimed films', 'TMDB', topMovies.items);
      } else if (normCat === 'MOVIES') {
        const [trending, popular, nowPlaying, topRated, upcoming] = await Promise.all([
          safe(this.listMovies({ feed: 'trending' })),
          safe(this.listMovies({ feed: 'popular' })),
          safe(this.listMovies({ feed: 'now_playing' })),
          safe(this.listMovies({ feed: 'top_rated' })),
          safe(this.listMovies({ feed: 'upcoming' }))
        ]);
        addShelf('movies_trending', 'Trending Movies', 'This week on TMDB', 'TMDB', trending.items);
        addShelf('movies_popular', 'Popular Movies', 'Most watched worldwide', 'TMDB', popular.items);
        addShelf('movies_now_playing', 'Latest / Now Playing', 'Currently in cinemas', 'TMDB', nowPlaying.items);
        addShelf('movies_top_rated', 'Top-Rated Movies', 'Highest rated on TMDB', 'TMDB', topRated.items);
        addShelf('movies_upcoming', 'Upcoming Movies', 'Coming soon to theatres', 'TMDB', upcoming.items);
      } else if (normCat === 'TV_SERIES') {
        const [trending, popular, airingToday, onTheAir, topRated] = await Promise.all([
          safe(this.listTvSeries({ feed: 'trending' })),
          safe(this.listTvSeries({ feed: 'popular' })),
          safe(this.listTvSeries({ feed: 'airing_today' })),
          safe(this.listTvSeries({ feed: 'on_the_air' })),
          safe(this.listTvSeries({ feed: 'top_rated' }))
        ]);
        addShelf('tv_trending', 'Trending TV Series', 'This week on TMDB', 'TMDB', trending.items);
        addShelf('tv_popular', 'Popular TV Series', 'Most watched shows', 'TMDB', popular.items);
        addShelf('tv_airing_today', 'Airing Today', 'Episodes airing today', 'TMDB', airingToday.items);
        addShelf('tv_on_the_air', 'Currently Airing', 'Active television seasons', 'TMDB', onTheAir.items);
        addShelf('tv_top_rated', 'Top-Rated TV Series', 'Highest rated shows', 'TMDB', topRated.items);
      } else if (normCat === 'ANIME') {
        const [trending, popular, seasonal, upcoming, topRated] = await Promise.all([
          safe(this.listAnime({ feed: 'trending' })),
          safe(this.listAnime({ feed: 'popular' })),
          safe(this.listAnime({ feed: 'seasonal' })),
          safe(this.listAnime({ feed: 'upcoming' })),
          safe(this.listAnime({ feed: 'top_rated' }))
        ]);
        addShelf('anime_trending', 'Trending Anime', 'Live via AniList', 'AniList', trending.items);
        addShelf('anime_popular', 'Popular Anime', 'All-time fan favourites', 'AniList', popular.items);
        addShelf('anime_seasonal', 'Seasonal Anime', 'Airing this season', 'AniList', seasonal.items);
        addShelf('anime_upcoming', 'Upcoming Anime', 'Announced upcoming releases', 'AniList', upcoming.items);
        addShelf('anime_top_rated', 'Top-Rated Anime', 'Highest scored on AniList', 'AniList', topRated.items);
      } else if (normCat === 'BOLLYWOOD') {
        const [popular, topRated] = await Promise.all([
          safe(this.listMovies({ feed: 'popular', language: 'hi' })),
          safe(this.listMovies({ feed: 'top_rated', language: 'hi' }))
        ]);
        addShelf('bollywood_popular', 'Popular Bollywood', 'Hindi cinema via TMDB', 'TMDB', popular.items);
        addShelf('bollywood_top', 'Top-Rated Bollywood', 'Critically acclaimed Hindi films', 'TMDB', topRated.items);
      } else if (normCat === 'KDRAMA') {
        const [popular, topRated] = await Promise.all([
          safe(this.listTvSeries({ feed: 'popular', language: 'ko', originCountry: 'KR' })),
          safe(this.listTvSeries({ feed: 'top_rated', language: 'ko', originCountry: 'KR' }))
        ]);
        addShelf('kdrama_popular', 'Popular K-Dramas', 'Korean television via TMDB', 'TMDB', popular.items);
        addShelf('kdrama_top', 'Top-Rated K-Dramas', 'Highest rated Korean dramas', 'TMDB', topRated.items);
      } else if (normCat === 'JDRAMA') {
        const popular = await safe(this.listTvSeries({ feed: 'popular', language: 'ja', originCountry: 'JP', excludeGenres: '16' }));
        addShelf('jdrama_popular', 'Popular J-Dramas', 'Japanese live-action series', 'TMDB', popular.items);
      } else if (normCat === 'CDRAMA') {
        const popular = await safe(this.listTvSeries({ feed: 'popular', language: 'zh', originCountry: 'CN' }));
        addShelf('cdrama_popular', 'Popular C-Dramas', 'Chinese television via TMDB', 'TMDB', popular.items);
      } else if (normCat === 'DOCUMENTARY') {
        const [movies, tv] = await Promise.all([
          safe(this.listMovies({ feed: 'popular', genre: 'Documentary' })),
          safe(this.listTvSeries({ feed: 'popular', genre: 'Documentary' }))
        ]);
        addShelf('doc_movies', 'Documentary Films', 'Live via TMDB', 'TMDB', movies.items);
        addShelf('doc_series', 'Documentary Series', 'Live via TMDB', 'TMDB', tv.items);
      } else if (normCat === 'ANIMATION') {
        const [movies, anime] = await Promise.all([
          safe(this.listMovies({ feed: 'popular', genre: 'Animation' })),
          safe(this.listAnime({ feed: 'popular' }))
        ]);
        addShelf('animation_movies', 'Animated Movies', 'Live via TMDB', 'TMDB', movies.items);
        addShelf('animation_anime', 'Popular Anime', 'Live via AniList', 'AniList', anime.items);
      } else if (normCat === 'INTERNATIONAL') {
        const [esMovies, frMovies, koMovies] = await Promise.all([
          safe(this.listMovies({ feed: 'popular', language: 'es' })),
          safe(this.listMovies({ feed: 'popular', language: 'fr' })),
          safe(this.listMovies({ feed: 'popular', language: 'ko' }))
        ]);
        addShelf('intl_spanish', 'Spanish Cinema', 'Live via TMDB', 'TMDB', esMovies.items);
        addShelf('intl_french', 'French Cinema', 'Live via TMDB', 'TMDB', frMovies.items);
        addShelf('intl_korean', 'Korean Cinema', 'Live via TMDB', 'TMDB', koMovies.items);
      }

      const hero = shelves.flatMap((s) => s.items).find((i) => i.backdropUrl) || shelves[0]?.items?.[0] || null;
      return {
        category: normCat,
        tmdbConfigured: this.isTmdbConfigured,
        hero,
        shelves
      };
    });
  }
}
