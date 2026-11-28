const TMDB_BASE = 'https://api.themoviedb.org/3';

const GENRE_MAP = {
  28: 'Action', 12: 'Adventure', 16: 'Animation', 35: 'Comedy', 80: 'Crime',
  99: 'Documentary', 18: 'Drama', 10751: 'Family', 14: 'Fantasy', 36: 'History',
  27: 'Horror', 10402: 'Music', 9648: 'Mystery', 10749: 'Romance', 878: 'Sci-Fi',
  53: 'Thriller', 10752: 'War', 37: 'Western', 10759: 'Action & Adventure', 10765: 'Sci-Fi & Fantasy'
};

function tmdbImg(path, size = 'w500') {
  if (!path) return '';
  return path.startsWith('http') ? path : `https://image.tmdb.org/t/p/${size}${path}`;
}

export function buildTmdbDiscoverUrl(category, page, apiKey = '') {
  const isTv = ['TV_SERIES', 'KDRAMA', 'JDRAMA', 'CDRAMA', 'ANIME'].includes(category);
  const endpoint = isTv ? '/discover/tv' : '/discover/movie';
  const url = new URL(`${TMDB_BASE}${endpoint}`);
  if (apiKey) url.searchParams.set('api_key', apiKey);
  url.searchParams.set('language', 'en-US');
  url.searchParams.set('include_adult', 'false');
  url.searchParams.set('sort_by', 'popularity.desc');
  url.searchParams.set('page', String(page));

  if (category === 'BOLLYWOOD') url.searchParams.set('with_original_language', 'hi');
  if (category === 'KDRAMA') { url.searchParams.set('with_original_language', 'ko'); url.searchParams.set('with_origin_country', 'KR'); }
  if (category === 'JDRAMA') { url.searchParams.set('with_original_language', 'ja'); url.searchParams.set('with_origin_country', 'JP'); url.searchParams.set('without_genres', '16'); }
  if (category === 'CDRAMA') { url.searchParams.set('with_original_language', 'zh'); url.searchParams.set('with_origin_country', 'CN'); }
  if (category === 'DOCUMENTARY') url.searchParams.set('with_genres', '99');
  if (category === 'ANIMATION') url.searchParams.set('with_genres', '16');
  if (category === 'ANIME') { url.searchParams.set('with_genres', '16'); url.searchParams.set('with_original_language', 'ja'); }
  if (category === 'INTERNATIONAL') url.searchParams.set('with_original_language', 'es');
  return { url: url.toString(), isTv };
}

export function parseTmdbPage(json, category, isTv, requestedPage = 1) {
  const results = json?.results || [];
  const totalPages = Number(json?.total_pages || requestedPage);
  const items = [];
  for (const r of results) {
    if (!r?.id) continue;
    const title = String(isTv ? (r.name || r.title || '') : (r.title || r.name || '')).trim();
    if (!title) continue;
    const originalTitle = String(isTv ? (r.original_name || '') : (r.original_title || '')).trim();
    const releaseDate = String(isTv ? (r.first_air_date || '') : (r.release_date || ''));
    const yearMatch = releaseDate.match(/(19|20)\d{2}/);
    const releaseYear = yearMatch ? Number(yearMatch[0]) : 0;
    const genres = (r.genre_ids || []).map((id) => GENRE_MAP[id]).filter(Boolean);
    const posterUrl = tmdbImg(r.poster_path, 'w500');
    const backdropUrl = tmdbImg(r.backdrop_path, 'w780') || posterUrl;
    const isAnime = category === 'ANIME' || (r.original_language === 'ja' && genres.includes('Animation'));

    items.push({
      title,
      originalTitle,
      alternateTitles: originalTitle && originalTitle.toLowerCase() !== title.toLowerCase() ? [originalTitle] : [],
      overview: String(r.overview || '').trim(),
      mediaType: isAnime ? 'ANIME' : (isTv ? 'SERIES' : 'MOVIE'),
      category: category || (isTv ? 'TV_SERIES' : 'MOVIES'),
      releaseDate,
      releaseYear,
      originalLanguage: String(r.original_language || ''),
      country: '',
      runtimeMinutes: 0,
      status: '',
      genres: genres.slice(0, 12),
      studios: [],
      posterUrl,
      backdropUrl,
      popularity: Number(r.popularity) || 0,
      tmdbRating: Math.min(10, Math.max(0, Number(r.vote_average) || 0)),
      anilistRating: 0,
      movieboxRating: 0,
      tmdbId: String(r.id),
      anilistId: '',
      imdbId: '',
      movieboxId: '',
      primaryProvider: 'TMDB'
    });
  }
  return { items, page: requestedPage, hasNextPage: requestedPage < totalPages };
}

export async function fetchTmdbPage(category = 'MOVIES', page = 1) {
  const readToken = (process.env.TMDB_READ_TOKEN || '').trim().replace(/^Bearer\s+/i, '');
  const apiKey = (process.env.TMDB_API_KEY || '').trim();
  const hasReadToken = readToken && readToken !== 'YOUR_TMDB_READ_TOKEN';
  const hasApiKey = apiKey && apiKey !== 'YOUR_TMDB_API_KEY';

  if (!hasReadToken && !hasApiKey) {
    throw new Error('TMDB_READ_TOKEN (or TMDB_API_KEY) environment variable is not configured on the ingestion worker.');
  }

  const useBearer = hasReadToken || (apiKey.startsWith('eyJ') && apiKey.split('.').length >= 3);
  const bearerValue = hasReadToken ? readToken : apiKey;
  const { url, isTv } = buildTmdbDiscoverUrl(category, page, useBearer ? '' : apiKey);
  const headers = { Accept: 'application/json' };
  if (useBearer) {
    headers.Authorization = `Bearer ${bearerValue}`;
  }

  const res = await fetch(url, { headers });
  if (res.status === 429) {
    const retryAfter = Number(res.headers.get('retry-after') || 2);
    const err = new Error('TMDB rate limit (HTTP 429)');
    err.retryAfterMs = retryAfter * 1000;
    throw err;
  }
  if (!res.ok) throw new Error(`TMDB HTTP ${res.status}`);
  const json = await res.json();
  return parseTmdbPage(json, category, isTv, page);
}
