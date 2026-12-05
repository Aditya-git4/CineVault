/**
 * Nyaa.si playback provider adapter (`nyaa`).
 *
 * Nyaa is the release index that Shana Project, AnimeTosho and most anime
 * torrent aggregators consume. Its public RSS search returns one item per
 * release with the info hash, size, seeders and category, so no HTML scraping
 * or browser is involved.
 *
 * This provider is deliberately a **fallback**:
 * - It only supplies torrents, which the existing `torrent-bridge` streams from
 *   a tmpfs while downloading.
 * - It is registered after the DDL providers, so a working AnimePahe/AnimeTosho
 *   source always wins. It exists for older or obscure titles (and for
 *   absolute-numbered long-runners) that DDL indexes miss.
 * - It reuses the exact release parser/scorer as AnimeTosho, so title, season,
 *   episode and dub/sub ranking stay consistent across providers.
 */

import { createHash } from 'node:crypto';

import { PLAYBACK_STATUS, normalizeSource } from '../types.mjs';
import { fetchSearchFeed, DEFAULT_NYAA_BASE_URL } from '../nyaa/rssClient.mjs';
import { parseReleaseTitle, rankReleases } from '../animetosho/releaseMatcher.mjs';
import { MIN_INTERNAL_TOKEN_LEN } from './animeToshoProvider.mjs';

function encodeQuery(query = {}) {
  return Buffer.from(JSON.stringify(query), 'utf8').toString('base64url');
}

function decodeQuery(value = '') {
  try {
    const parsed = JSON.parse(Buffer.from(String(value), 'base64url').toString('utf8'));
    return parsed && typeof parsed === 'object' ? parsed : null;
  } catch {
    return null;
  }
}

function encodeMagnet(magnet = '') {
  return Buffer.from(String(magnet), 'utf8').toString('base64url');
}

function hashKey(value = '') {
  return createHash('sha1').update(String(value)).digest('hex').slice(0, 24);
}

function dedupeStrings(values = []) {
  const seen = new Set();
  const out = [];
  for (const value of values) {
    const clean = String(value || '').trim();
    if (!clean) continue;
    const key = clean.toLowerCase();
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(clean);
  }
  return out;
}

/**
 * AniList models a sequel as its own entry with season 1, while release names
 * use the franchise season ("Black Clover 2nd Season", "Black Clover Season
 * 2"). Recover that release season from the entry title so Nyaa searches and
 * the bridge's file picker target the right season.
 */
export function seasonFromTitles(titles = []) {
  for (const title of titles) {
    const text = String(title || '');
    const seasonWord = text.match(/\bSeason\s*(\d{1,2})\b/i)
      || text.match(/\b(\d{1,2})(?:st|nd|rd|th)\s*Season\b/i);
    if (seasonWord) {
      const value = Number(seasonWord[1]);
      if (value > 0) return value;
    }
  }
  return 0;
}

/** Search variants for one episode number ("7", "07", "1163"). */
function episodeVariants(number) {
  const num = Number(number) || 0;
  if (num <= 0) return [];
  const variants = [String(num)];
  if (num < 100) variants.push(String(num).padStart(2, '0'));
  if (num < 10) variants.push(String(num).padStart(3, '0'));
  return variants;
}

export class NyaaProvider {
  constructor({
    baseUrl = DEFAULT_NYAA_BASE_URL,
    torrentBridgeBaseUrl = '',
    torrentBridgeToken = '',
    enabled = false,
    timeoutMs = 15000,
    feedTimeoutMs = 9000,
    maxCandidates = 2,
    minSeeders = 1,
    numbering = null,
    fetchImpl = fetch
  } = {}) {
    this.id = 'nyaa';
    this.displayName = 'Nyaa';
    this.providerCode = 'NYAA';
    this.isOptional = true;
    this.supportedMediaTypes = ['ANIME'];
    this.supportedAudio = ['sub', 'dub'];
    // Last resort: never probed when another provider already produced a
    // playable source for the requested audio.
    this.fallbackOnly = true;

    this.baseUrl = String(baseUrl || DEFAULT_NYAA_BASE_URL).trim().replace(/\/+$/, '');
    this.torrentBridgeBaseUrl = String(torrentBridgeBaseUrl || '').trim().replace(/\/+$/, '');
    this.torrentBridgeToken = String(torrentBridgeToken || '').trim();
    this.hasTorrentToken = this.torrentBridgeToken.length >= MIN_INTERNAL_TOKEN_LEN;

    this.requestedEnabled = Boolean(enabled);
    this.enabled = this.requestedEnabled
      && this.baseUrl.length > 0
      && this.torrentBridgeBaseUrl.length > 0
      && this.hasTorrentToken;

    this.timeoutMs = Math.max(5000, Number(timeoutMs) || 15000);
    this.feedTimeoutMs = Math.max(3000, Number(feedTimeoutMs) || 9000);
    this.maxCandidates = Math.max(1, Math.min(4, Number(maxCandidates) || 2));
    this.minSeeders = Math.max(0, Number(minSeeders) || 0);
    this.numbering = numbering;
    this.fetchImpl = fetchImpl;

    this.feedCache = new Map();
    this.feedCacheTtlMs = 5 * 60 * 1000;
    this.maxFeedCacheEntries = 200;
  }

  get isConfigured() {
    return this.baseUrl.length > 0
      && this.torrentBridgeBaseUrl.length > 0
      && this.hasTorrentToken;
  }

  async matchMedia(target = {}) {
    if (!this.enabled) return null;
    const title = String(target.title || '').trim();
    const originalTitle = String(target.originalTitle || '').trim();
    if (!title && !originalTitle) return null;

    const query = {
      titles: dedupeStrings([
        title || originalTitle,
        originalTitle,
        ...(Array.isArray(target.alternateTitles) ? target.alternateTitles.slice(0, 4) : [])
      ]).slice(0, 5),
      tmdbId: String(target.tmdbId || '').trim(),
      releaseYear: String(target.releaseYear || '').trim()
    };

    return {
      externalId: `nyaa:${encodeQuery(query)}`,
      title: query.titles[0],
      mediaType: 'ANIME',
      reason: 'SEARCH_QUERY'
    };
  }

  async checkHealth() {
    if (!this.requestedEnabled) {
      return { healthy: false, configured: this.isConfigured, enabled: false, message: 'Disabled via NYAA_ENABLED=false' };
    }
    if (!this.isConfigured) {
      return { healthy: false, configured: false, enabled: false, message: 'NYAA requires TORRENT_BRIDGE_BASE_URL + a >=16-char token.' };
    }
    const started = Date.now();
    try {
      const items = await this.fetchItems('frieren');
      return {
        healthy: items.length > 0,
        configured: true,
        enabled: true,
        latencyMs: Date.now() - started,
        message: items.length > 0 ? 'Nyaa RSS reachable' : 'Nyaa RSS returned no items'
      };
    } catch (err) {
      return {
        healthy: false,
        configured: true,
        enabled: true,
        latencyMs: Date.now() - started,
        message: err?.name === 'AbortError' ? 'Nyaa RSS timed out' : (err?.message || 'Nyaa unreachable')
      };
    }
  }

  async fetchItems(query) {
    const key = String(query || '').toLowerCase();
    const cached = this.feedCache.get(key);
    if (cached && Date.now() - cached.savedAt < this.feedCacheTtlMs) return cached.items;

    const items = await fetchSearchFeed({
      query,
      baseUrl: this.baseUrl,
      timeoutMs: this.feedTimeoutMs,
      fetchImpl: this.fetchImpl
    });
    this.feedCache.set(key, { items, savedAt: Date.now() });
    if (this.feedCache.size > this.maxFeedCacheEntries) {
      const oldest = [...this.feedCache.entries()].sort((a, b) => a[1].savedAt - b[1].savedAt)[0];
      if (oldest) this.feedCache.delete(oldest[0]);
    }
    return items;
  }

  /**
   * Nyaa throttles bursts of RSS requests, and a dropped query silently hides
   * a whole release group. Fetch with a small worker pool instead of firing
   * every query at once.
   */
  async fetchQueries(queries = [], concurrency = 4) {
    const results = new Array(queries.length);
    let next = 0;
    const workers = Array.from(
      { length: Math.min(Math.max(1, concurrency), queries.length) },
      async () => {
        while (next < queries.length) {
          const index = next;
          next += 1;
          try {
            results[index] = { status: 'fulfilled', value: await this.fetchItems(queries[index]) };
          } catch (error) {
            results[index] = { status: 'rejected', reason: error };
          }
        }
      }
    );
    await Promise.all(workers);
    return results;
  }

  /**
   * Build a two-phase query plan.
   *
   * Phase 1 uses precise season/episode forms that are cheap and high-signal.
   * Phase 2 falls back to the looser dash/EP/number forms that older release
   * groups still use. Splitting them lets a well-indexed show stop after ~4
   * queries instead of paying for the whole sweep.
   */
  buildSearchQueries(titles, numbers, { season = 0, episode = 0 } = {}) {
    const pad = (value) => String(value).padStart(2, '0');
    const hasEpisode = Number(season) > 0 && Number(episode) > 0;

    const preciseFor = (title) => {
      if (!hasEpisode) return [];
      return [
        `${title} S${pad(season)}E${pad(episode)}`,
        `${title} S${Number(season)}E${Number(episode)}`,
        `${title} S${pad(season)}E${pad(episode)} dub`,
        `${title} dual audio`
      ];
    };

    const extendedFor = (title) => {
      const list = [];
      // Alternate audio discovery: even a sub-first request must learn that a
      // dub/dual-audio release exists, or the player can never offer it.
      list.push(`${title} dual audio`);
      for (const number of numbers.slice(0, 2)) {
        for (const variant of episodeVariants(number).slice(0, 2)) {
          list.push(`${title} ${variant} dub`);
        }
      }
      for (const number of numbers.slice(0, 3)) {
        for (const variant of episodeVariants(number).slice(0, 2)) {
          list.push(`${title} - ${variant}`);
          list.push(`${title} EP${variant}`);
          list.push(`${title} ${variant}`);
        }
      }
      return list;
    };

    // Interleave titles so a low cap still queries every title (the English
    // and native names often match different release groups).
    const interleave = (builder) => {
      const perTitle = titles.slice(0, 2).map((title) => dedupeStrings(builder(title)));
      const queries = [];
      const longest = perTitle.reduce((max, list) => Math.max(max, list.length), 0);
      for (let index = 0; index < longest; index += 1) {
        for (const list of perTitle) {
          if (list[index]) queries.push(list[index]);
        }
      }
      return dedupeStrings(queries);
    };

    const precise = interleave(preciseFor);
    const preciseKeys = new Set(precise.map((query) => query.toLowerCase()));
    const extended = interleave(extendedFor)
      .filter((query) => !preciseKeys.has(query.toLowerCase()));
    return { precise, extended };
  }

  async collectReleases(titles, numbers, audioPreference = 'sub', { season = 0, episode = 0, stopWhen = null } = {}) {
    const { precise, extended } = this.buildSearchQueries(titles, numbers, { season, episode });
    const collected = [];
    const seen = new Set();
    const merge = (results) => {
      for (const result of results) {
        if (result.status !== 'fulfilled') continue;
        for (const item of result.value) {
          const key = item.infoHash || item.guid || item.title;
          if (seen.has(key) || !item.magnet) continue;
          seen.add(key);
          collected.push({ ...item, parsed: parseReleaseTitle(item.title) });
        }
      }
    };

    const preciseQueries = precise.slice(0, 8);
    if (preciseQueries.length > 0) {
      merge(await this.fetchQueries(preciseQueries, 4));
      // Both audio kinds are already playable and matched a single episode:
      // the remaining loose queries cannot improve the answer materially.
      if (stopWhen && collected.length > 0 && stopWhen(collected)) return collected;
    }

    const remaining = Math.max(0, 16 - preciseQueries.length);
    const extendedQueries = extended.slice(0, remaining);
    if (extendedQueries.length > 0) {
      merge(await this.fetchQueries(extendedQueries, 4));
    }
    return collected;
  }

  /**
   * True when the precise phase already found a concrete single episode for
   * the requested audio plus at least one source for the other audio kind.
   */
  hasPreciseCoverage(releases, { titles, season, numbers, audioPreference, absoluteNumber = 0, relativeNumber = 0, releaseYear = 0 }) {
    const ranked = this.rankForCandidates(releases, {
      titles,
      season,
      numbers,
      audioPreference,
      absoluteNumber,
      relativeNumber,
      releaseYear
    });
    const singleKinds = new Set();
    for (const entry of ranked) {
      const parsed = entry.release?.parsed;
      if (!parsed || parsed.isBatch) continue;
      if (!(Number(parsed.episode) > 0)) continue;
      singleKinds.add(String(parsed.audioKind || '').toLowerCase());
    }
    const requested = String(audioPreference || 'sub').toLowerCase() === 'dub' ? 'dub' : 'sub';
    const alternate = requested === 'dub' ? 'sub' : 'dub';
    const coversLoosely = (kind) => singleKinds.has(kind) || singleKinds.has('multi');
    return singleKinds.has(requested) && coversLoosely(alternate);
  }

  rankForCandidates(releases, { titles, season, numbers, audioPreference, absoluteNumber = 0, relativeNumber = 0, releaseYear = 0 }) {
    const absolute = Number(absoluteNumber) || 0;
    const relative = Number(relativeNumber) || 0;
    // For long-runners the index uses one continuous episode number (1162),
    // while the app says S23E07. If a seasonless release matches only the
    // relative number ("One Piece - 07"), it is almost certainly an early
    // episode, so push it below every absolute match. Releases that name the
    // season explicitly ("S23E07") keep their full score.
    const longRunner = absolute > 0 && relative > 0 && absolute !== relative;

    const merged = new Map();
    for (const number of numbers) {
      const ranked = rankReleases(releases, {
        title: titles[0],
        titles,
        season,
        episode: number,
        // Lets "S01E1162" pass the season check when 1162 is the absolute
        // number even though the app reports S23E07.
        absoluteEpisode: absolute,
        releaseYear: Number(releaseYear) || 0,
        audioPreference
      }, { limit: 30 });

      for (const entry of ranked) {
        const key = entry.release.infoHash || entry.release.guid || entry.release.title;
        const seeders = Number(entry.release.seeders) || 0;
        if (seeders < this.minSeeders) continue;
        const seasonlessRelative = longRunner
          && number === relative
          && !(Number(entry.release.parsed?.season) > 0);
        let total = entry.score
          + Math.min(seeders, 200) / 10
          + (entry.release.trusted ? 3 : 0);
        if (seasonlessRelative) total -= 25;
        const existing = merged.get(key);
        if (!existing || total > existing.score) {
          merged.set(key, { ...entry, matchedEpisode: number, score: total });
        }
      }
    }
    return [...merged.values()].sort((a, b) => b.score - a.score);
  }

  buildTorrentSource(entry, { season = 0 } = {}) {
    const magnet = entry?.release?.magnet;
    if (!magnet) return null;
    const params = new URLSearchParams({ magnet: encodeMagnet(magnet) });
    const matched = Number(entry.matchedEpisode) || 0;
    if (matched > 0) params.set('episode', String(matched));
    if (Number(season) > 0) params.set('season', String(Number(season)));
    const uri = `${this.torrentBridgeBaseUrl}/api/torrent/stream?${params.toString()}`;
    return normalizeSource({
      provider: this.displayName,
      sourceProviderId: 'nyaa:torrent',
      uri,
      quality: entry.release.parsed?.quality || 'Auto',
      audioLanguage: entry.release.parsed?.audioLabel || 'Original',
      audioKind: entry.release.parsed?.audioKind || 'original',
      codec: entry.release.parsed?.codec || '',
      sizeLabel: entry.release.sizeLabel || '',
      headers: { 'X-Internal-Token': this.torrentBridgeToken },
      streamId: `nyaa:torrent:${hashKey(magnet)}`
    });
  }

  async resolveSources({ externalId = '', season = 1, episode = 1, audioPreference = 'sub' } = {}) {
    if (!this.enabled) {
      return {
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'Nyaa provider is disabled.'
      };
    }

    const key = String(externalId).startsWith('nyaa:')
      ? String(externalId).slice('nyaa:'.length)
      : '';
    const query = decodeQuery(key);
    if (!query || !Array.isArray(query.titles) || query.titles.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'Nyaa query context expired; re-run the availability check.'
      };
    }

    const requested = String(audioPreference || 'sub').toLowerCase() === 'dub' ? 'dub' : 'sub';
    // AniList models a sequel as its own entry with season 1, but release names
    // use the franchise season ("Black Clover 2nd Season"). Use the
    // title-derived season for release matching and file selection; keep the
    // caller's season for absolute-episode numbering, which is entry-relative.
    const releaseSeason = seasonFromTitles(query.titles) || (Number(season) || 0);
    const numbers = this.numbering
      ? await this.numbering.episodeCandidates({ tmdbId: query.tmdbId, season, episode })
      : [Number(episode) || 0];
    const wanted = numbers.filter((num) => num > 0);
    if (wanted.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'Nyaa needs a season/episode to search.'
      };
    }

    const absolute = this.numbering
      ? await this.numbering.absoluteEpisode({ tmdbId: query.tmdbId, season, episode })
      : null;

    let releases = [];
    try {
      releases = await this.collectReleases(query.titles, wanted, requested, {
        season: releaseSeason,
        episode: Number(episode) || 0,
        stopWhen: (partial) => this.hasPreciseCoverage(partial, {
          titles: query.titles,
          season: releaseSeason,
          numbers: wanted,
          audioPreference: requested,
          absoluteNumber: absolute,
          relativeNumber: Number(episode) || 0,
          releaseYear: query.releaseYear
        })
      });
    } catch (err) {
      return {
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: err?.message || 'Nyaa RSS request failed.'
      };
    }

    if (releases.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'Nyaa returned no release for this episode.'
      };
    }

    const ranked = this.rankForCandidates(releases, {
      titles: query.titles,
      season: releaseSeason,
      numbers: wanted,
      audioPreference: requested,
      absoluteNumber: absolute,
      relativeNumber: Number(episode) || 0,
      releaseYear: query.releaseYear
    });

    // Supply at least one playable torrent per advertised audio kind, not just
    // for the requested preference. This is what lets the player show
    // "English Dub" for a sub-first launch and actually play it on switch.
    const sources = [];
    const usedKeys = new Set();
    const advertised = [];
    const kindCovers = (kind) => (kind === 'dub' ? ['dub', 'multi'] : kind === 'sub' ? ['sub', 'multi'] : []);
    const cap = Math.max(this.maxCandidates, 2);
    const addEntry = (entry) => {
      if (!entry || sources.length >= cap) return false;
      const source = this.buildTorrentSource(entry, { season: releaseSeason });
      if (!source || !source.supported || source.isDrmProtected) return false;
      const key = source.streamId || source.uri;
      if (usedKeys.has(key)) return false;
      usedKeys.add(key);
      sources.push(source);
      return true;
    };

    for (const kind of [requested, requested === 'dub' ? 'sub' : 'dub']) {
      const entry = ranked.find((item) => kindCovers(kind).includes(item.release.parsed?.audioKind));
      if (!entry) continue;
      const added = addEntry(entry);
      const covered = added || sources.some((source) => kindCovers(kind).includes(String(source.audioKind || '').toLowerCase()));
      if (covered && !advertised.includes(kind)) advertised.push(kind);
    }
    // Fill any leftover slots with the next best streams.
    for (const entry of ranked) {
      if (sources.length >= cap) break;
      addEntry(entry);
    }

    if (sources.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'Nyaa found releases but none could be turned into a stream.'
      };
    }

    const languages = [];
    if (advertised.includes('dub')) languages.push({ id: 'dub', label: 'English Dub', languageCode: 'en', isDub: true });
    if (advertised.includes('sub')) languages.push({ id: 'sub', label: 'Japanese (Sub)', languageCode: 'ja', isDub: false });

    const activeLanguageId = languages.find((language) => language.id === requested)?.id
      || languages[0]?.id
      || '';
    return {
      status: PLAYBACK_STATUS.AVAILABLE,
      sources,
      subtitles: [],
      languages,
      activeLanguageId,
      message: `Nyaa torrent ${sources[0].quality}`.trim()
    };
  }
}

export { episodeVariants };
