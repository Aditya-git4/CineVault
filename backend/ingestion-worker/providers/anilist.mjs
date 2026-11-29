const ANILIST_URL = 'https://graphql.anilist.co';

const DISCOVER_QUERY = `
query ($page: Int, $perPage: Int) {
  Page(page: $page, perPage: $perPage) {
    pageInfo { currentPage lastPage hasNextPage }
    media(type: ANIME, format_in: [TV, TV_SHORT, MOVIE, SPECIAL, OVA, ONA], isAdult: false, sort: POPULARITY_DESC) {
      id
      idMal
      title { romaji english native }
      format
      status
      description(asHtml: false)
      startDate { year month day }
      seasonYear
      episodes
      duration
      countryOfOrigin
      genres
      averageScore
      popularity
      coverImage { extraLarge large }
      bannerImage
      studios(isMain: true) { nodes { name } }
    }
  }
}
`;

function cleanHtml(raw) {
  return String(raw ?? '')
    .replace(/<br\s*\/?>/gi, '\n')
    .replace(/<[^>]+>/g, '')
    .replace(/&quot;/g, '"')
    .replace(/&amp;/g, '&')
    .replace(/&#39;/g, "'")
    .trim();
}

export function parseAniListPage(json, requestedPage = 1) {
  const pageObj = json?.data?.Page;
  if (!pageObj) return { items: [], hasNextPage: false, page: requestedPage };
  const items = [];
  for (const m of pageObj.media || []) {
    if (!m?.id) continue;
    const title = (m.title?.english || m.title?.romaji || m.title?.native || '').trim();
    if (!title) continue;
    const year = m.seasonYear || m.startDate?.year || 0;
    const releaseDate = year && m.startDate?.month && m.startDate?.day
      ? `${String(year).padStart(4, '0')}-${String(m.startDate.month).padStart(2, '0')}-${String(m.startDate.day).padStart(2, '0')}`
      : (year ? String(year) : '');
    const score = m.averageScore ? Math.min(10, Math.max(0, m.averageScore / 10)) : 0;
    const posterUrl = m.coverImage?.extraLarge || m.coverImage?.large || '';
    const backdropUrl = m.bannerImage || posterUrl;
    const alts = [m.title?.english, m.title?.romaji, m.title?.native]
      .filter((v) => v && v.toLowerCase() !== title.toLowerCase());

    items.push({
      title,
      originalTitle: m.title?.native || m.title?.romaji || '',
      alternateTitles: Array.from(new Set(alts)),
      overview: cleanHtml(m.description),
      mediaType: 'ANIME',
      category: 'ANIME',
      releaseDate,
      releaseYear: Number(year) || 0,
      originalLanguage: m.countryOfOrigin === 'KR' ? 'ko' : m.countryOfOrigin === 'CN' ? 'zh' : 'ja',
      country: m.countryOfOrigin === 'JP' ? 'Japan' : m.countryOfOrigin === 'KR' ? 'South Korea' : (m.countryOfOrigin || 'Japan'),
      runtimeMinutes: Number(m.duration) || 0,
      status: m.status || '',
      genres: (m.genres || []).slice(0, 12),
      studios: (m.studios?.nodes || []).map((n) => n.name).filter(Boolean).slice(0, 12),
      posterUrl,
      backdropUrl,
      popularity: Number(m.popularity) || 0,
      anilistRating: score,
      tmdbRating: 0,
      movieboxRating: 0,
      anilistId: String(m.id),
      tmdbId: '',
      imdbId: '',
      movieboxId: '',
      primaryProvider: 'ANILIST'
    });
  }
  return {
    items,
    page: requestedPage,
    hasNextPage: Boolean(pageObj.pageInfo?.hasNextPage)
  };
}

export async function fetchAniListPage(page = 1, perPage = 25) {
  const res = await fetch(ANILIST_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify({ query: DISCOVER_QUERY, variables: { page, perPage } })
  });
  if (res.status === 429) {
    const retryAfter = Number(res.headers.get('retry-after') || 2);
    const err = new Error('AniList rate limit (HTTP 429)');
    err.retryAfterMs = retryAfter * 1000;
    throw err;
  }
  if (!res.ok) throw new Error(`AniList HTTP ${res.status}`);
  const json = await res.json();
  return parseAniListPage(json, page);
}
