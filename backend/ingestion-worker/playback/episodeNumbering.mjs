/**
 * Absolute-episode numbering helper.
 *
 * TMDB (and therefore the Android app) addresses long-running anime as
 * `season`/`episode`, e.g. One Piece `S23E07`. Release indexes (Nyaa,
 * AnimePahe, Kickassanime) address the same episode by its absolute number,
 * e.g. `1163`. Without a translation layer the release matcher rejects every
 * candidate and playback ends in `NO_STREAM_FOUND`.
 *
 * TMDB's `/tv/{id}` payload lists every season with its `episode_count`, so the
 * absolute number is simply the sum of the earlier seasons plus the current
 * episode — one cached request per show, no per-episode traffic.
 *
 * The helper is intentionally read-only and failure-tolerant: if TMDB is not
 * configured, the id is unknown, or the request fails, callers keep the plain
 * season-relative episode and behave exactly as before.
 */

const DEFAULT_BASE_URL = 'https://api.themoviedb.org/3';

function positiveInt(value) {
  const num = Number(value);
  return Number.isFinite(num) && num > 0 ? Math.floor(num) : 0;
}

export class EpisodeNumbering {
  constructor({
    apiKey = '',
    readToken = '',
    baseUrl = DEFAULT_BASE_URL,
    timeoutMs = 8000,
    ttlMs = 6 * 60 * 60 * 1000,
    fetchImpl = fetch
  } = {}) {
    this.apiKey = String(apiKey || '').trim();
    this.readToken = String(readToken || '').trim();
    this.baseUrl = String(baseUrl || DEFAULT_BASE_URL).trim().replace(/\/+$/, '');
    this.timeoutMs = Math.max(2000, Number(timeoutMs) || 8000);
    this.ttlMs = Math.max(60_000, Number(ttlMs) || 6 * 60 * 60 * 1000);
    this.fetchImpl = fetchImpl;
    this.cache = new Map();
    this.maxEntries = 500;
  }

  get enabled() {
    return this.apiKey.length > 0 || this.readToken.length > 0;
  }

  async fetchSeasonCounts(tmdbId) {
    const id = String(tmdbId || '').trim();
    if (!this.enabled || !id) return null;

    const cached = this.cache.get(id);
    if (cached && Date.now() - cached.savedAt < this.ttlMs) return cached.counts;

    const url = new URL(`${this.baseUrl}/tv/${encodeURIComponent(id)}`);
    const headers = { Accept: 'application/json' };
    if (this.readToken) headers.Authorization = `Bearer ${this.readToken}`;
    else url.searchParams.set('api_key', this.apiKey);

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), this.timeoutMs);
    try {
      const resp = await this.fetchImpl(url.toString(), { method: 'GET', headers, signal: controller.signal });
      if (!resp.ok) return null;
      const data = await resp.json();
      const counts = new Map();
      for (const season of Array.isArray(data?.seasons) ? data.seasons : []) {
        const number = positiveInt(season?.season_number);
        if (number <= 0) continue;
        counts.set(number, positiveInt(season?.episode_count));
      }
      if (counts.size === 0) return null;

      if (this.cache.size >= this.maxEntries) {
        const oldest = [...this.cache.entries()].sort((a, b) => a[1].savedAt - b[1].savedAt)[0];
        if (oldest) this.cache.delete(oldest[0]);
      }
      this.cache.set(id, { counts, savedAt: Date.now() });
      return counts;
    } catch {
      return null;
    } finally {
      clearTimeout(timer);
    }
  }

  /**
   * Absolute episode number for a TMDB season/episode pair.
   * Returns null when it cannot be computed (or equals the relative number).
   */
  async absoluteEpisode({ tmdbId = '', season = 0, episode = 0 } = {}) {
    const seasonNum = positiveInt(season);
    const episodeNum = positiveInt(episode);
    if (!seasonNum || !episodeNum) return null;

    const counts = await this.fetchSeasonCounts(tmdbId);
    if (!counts) return null;
    let total = 0;
    for (const [number, count] of counts.entries()) {
      if (number < seasonNum) total += count;
    }
    if (total <= 0) return null;
    const absolute = total + episodeNum;
    return absolute > 0 ? absolute : null;
  }

  /**
   * Ordered episode numbers to try against a release index.
   * `[absolute, relative, ...small tolerance]` — the absolute number wins for
   * long-runners, while season-specific provider entries still match the
   * relative number.
   */
  async episodeCandidates({ tmdbId = '', season = 0, episode = 0 } = {}) {
    const relative = positiveInt(episode);
    if (!relative) return [];

    const absolute = await this.absoluteEpisode({ tmdbId, season, episode: relative });
    const ordered = [];
    const add = (value) => {
      const num = positiveInt(value);
      if (num > 0 && !ordered.includes(num)) ordered.push(num);
    };

    if (absolute && absolute !== relative) add(absolute);
    add(relative);
    // Long-running indexes occasionally drift by one (specials, recaps).
    // Only widen the search when the absolute number actually differs, so a
    // normal 12-episode season never matches its neighbour.
    if (absolute && absolute !== relative) {
      add(absolute - 1);
      add(absolute + 1);
    }
    return ordered;
  }
}
