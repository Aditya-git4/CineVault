export async function fetchMovieBoxHomePage() {
  const base = (process.env.MOVIEBOX_BASE_URL || '').trim().replace(/\/+$/, '');
  if (!base) {
    throw new Error('MOVIEBOX_BASE_URL environment variable is not configured.');
  }
  const headers = { Accept: 'application/json' };
  if (process.env.MOVIEBOX_AUTH_TOKEN) {
    headers.Authorization = process.env.MOVIEBOX_AUTH_TOKEN.startsWith('Bearer ')
      ? process.env.MOVIEBOX_AUTH_TOKEN
      : `Bearer ${process.env.MOVIEBOX_AUTH_TOKEN}`;
  }
  const res = await fetch(`${base}/home`, { headers });
  if (!res.ok) throw new Error(`MovieBox /home HTTP ${res.status}`);
  const root = await res.json();
  const container = root?.data || root;
  const rawItems = [];

  const sections = container?.operatingList || container?.sections || container?.shelves || [];
  if (Array.isArray(sections)) {
    for (const sec of sections) {
      const arr = sec?.subjects || sec?.subjectList || sec?.items || [];
      if (Array.isArray(arr)) rawItems.push(...arr);
    }
  }
  for (const key of ['trending', 'popular', 'movies', 'series', 'items', 'results']) {
    if (Array.isArray(container?.[key])) rawItems.push(...container[key]);
  }

  const seen = new Set();
  const items = [];
  for (const entry of rawItems) {
    const obj = entry?.subject || entry;
    const id = String(obj?.subjectId || obj?.subject_id || obj?.id || '').trim();
    const title = String(obj?.title || obj?.name || '').trim();
    if (!id || !title || seen.has(id)) continue;
    seen.add(id);

    const isSeries = obj?.subjectType === 2 || String(obj?.mediaType || obj?.type || '').toUpperCase().includes('SERIES');
    const yearMatch = String(obj?.releaseDate || obj?.year || '').match(/(19|20)\d{2}/);
    const posterUrl = String(obj?.poster || obj?.posterUrl || obj?.cover?.url || '');
    const backdropUrl = String(obj?.backdrop || obj?.backdropUrl || obj?.stills?.url || posterUrl);

    items.push({
      title,
      originalTitle: '',
      alternateTitles: [],
      overview: String(obj?.description || obj?.overview || ''),
      mediaType: isSeries ? 'SERIES' : 'MOVIE',
      category: isSeries ? 'TV_SERIES' : 'MOVIES',
      releaseDate: String(obj?.releaseDate || ''),
      releaseYear: yearMatch ? Number(yearMatch[0]) : 0,
      originalLanguage: '',
      country: String(obj?.countryName || obj?.country || ''),
      runtimeMinutes: 0,
      status: '',
      genres: typeof obj?.genre === 'string'
        ? obj.genre.split(/[,/]/).map((g) => g.trim()).filter(Boolean)
        : (Array.isArray(obj?.genres) ? obj.genres : []),
      studios: [],
      posterUrl,
      backdropUrl,
      popularity: 10,
      tmdbRating: 0,
      anilistRating: 0,
      movieboxRating: Math.min(10, Math.max(0, Number(obj?.imdbRatingValue || obj?.rating || 0))),
      tmdbId: '',
      anilistId: '',
      imdbId: '',
      movieboxId: id,
      primaryProvider: 'MOVIEBOX'
    });
  }
  return { items, page: 1, hasNextPage: false };
}
