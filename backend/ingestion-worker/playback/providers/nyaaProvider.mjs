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

function playableLanguages(languages = [], sources = []) {
  const kinds = new Set((sources || []).map((source) => source.audioKind));
  if (kinds.has('multi')) return languages;
  const filtered = (languages || []).filter((language) => kinds.has(language.id));
  return filtered.length > 0 ? filtered : languages;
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
      tmdbId: String(target.tmdbId || '').trim()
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

  async collectReleases(titles, numbers, audioPreference = 'sub') {
    const queries = [];
    for (const title of titles.slice(0, 2)) {
      for (const number of numbers.slice(0, 2)) {
        for (const variant of episodeVariants(number).slice(0, 2)) {
          queries.push(`${title} ${variant}`);
        }
      }
    }

    // Dub releases are tagged "English Dub" or "Dual Audio" in the release
    // title, but the default search query would never surface them. Add a
    // couple of targeted queries when the user asked for dub.
    if (String(audioPreference || '').toLowerCase() === 'dub' && titles[0]) {
      const primary = episodeVariants(numbers[0]).slice(0, 2);
      for (const variant of primary) queries.push(`${titles[0]} ${variant} dub`);
      queries.push(`${titles[0]} dual audio`);
    }

    const collected = [];
    const seen = new Set();
    const results = await Promise.allSettled(
      dedupeStrings(queries).slice(0, 8).map((query) => this.fetchItems(query))
    );
    for (const result of results) {
      if (result.status !== 'fulfilled') continue;
      for (const item of result.value) {
        const key = item.infoHash || item.guid || item.title;
        if (seen.has(key) || !item.magnet) continue;
        seen.add(key);
        collected.push({ ...item, parsed: parseReleaseTitle(item.title) });
      }
    }
    return collected;
  }

  rankForCandidates(releases, { titles, season, numbers, audioPreference, absoluteNumber = 0, relativeNumber = 0 }) {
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

    let releases = [];
    try {
      releases = await this.collectReleases(query.titles, wanted, requested);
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

    const absolute = this.numbering
      ? await this.numbering.absoluteEpisode({ tmdbId: query.tmdbId, season, episode })
      : null;

    const ranked = this.rankForCandidates(releases, {
      titles: query.titles,
      season: Number(season) || 0,
      numbers: wanted,
      audioPreference: requested,
      absoluteNumber: absolute,
      relativeNumber: Number(episode) || 0
    });

    const hasDub = ranked.some((entry) => entry.release.parsed?.audioKind === 'dub' || entry.release.parsed?.audioKind === 'multi');
    const hasSub = ranked.some((entry) => entry.release.parsed?.audioKind === 'sub' || entry.release.parsed?.audioKind === 'multi');
    const languages = [];
    if (hasDub) languages.push({ id: 'dub', label: 'English Dub', languageCode: 'en', isDub: true });
    if (hasSub) languages.push({ id: 'sub', label: 'Japanese (Sub)', languageCode: 'ja', isDub: false });

    const sources = [];
    for (const entry of ranked) {
      if (sources.length >= this.maxCandidates) break;
      const source = this.buildTorrentSource(entry, { season });
      if (source && source.supported && !source.isDrmProtected) sources.push(source);
    }

    if (sources.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_STREAM_FOUND,
        sources: [], subtitles: [], languages, activeLanguageId: '',
        message: 'Nyaa found releases but none could be turned into a stream.'
      };
    }

    const availableLanguages = playableLanguages(languages, sources);
    const activeLanguageId = availableLanguages.find((language) => language.id === requested)?.id
      || availableLanguages[0]?.id
      || '';
    return {
      status: PLAYBACK_STATUS.AVAILABLE,
      sources,
      subtitles: [],
      languages: availableLanguages,
      activeLanguageId,
      message: `Nyaa torrent ${sources[0].quality}`.trim()
    };
  }
}

export { episodeVariants };
