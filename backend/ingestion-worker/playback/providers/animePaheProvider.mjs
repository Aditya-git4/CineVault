/**
 * AnimePahe playback provider adapter (`animepahe`).
 *
 * AnimePahe is a genuine DDL site:
 *   search  -> /api?m=search&q=<title>            (JSON)
 *   episodes-> /api?m=release&id=<session>        (JSON, paginated)
 *   play    -> /play/<session>/<episode-session>  (HTML with #pickDownload)
 *   links   -> pahe.win / kwik.cx                 (anti-bot redirect)
 *   media   -> direct MP4 on the kwik CDN
 *
 * The site and kwik are Cloudflare-gated and reject datacenter HTTP clients
 * (`kwik.cx` answers 403 to plain curl), so every request goes through the
 * shared `animetosho-resolver` browser sidecar. The provider never stores media:
 * the relay streams the direct MP4 straight to the phone.
 *
 * Fault isolation and configuration mirror AnimeToshoProvider:
 * - Disabled unless explicitly enabled and the resolver is configured.
 * - Every failure becomes a provider status, never a throw.
 * - matchMedia() is local (no network) so availability checks stay cheap; the
 *   search happens lazily in resolveSources().
 */

import crypto from 'node:crypto';

import { PLAYBACK_STATUS, fetchWithTimeout, normalizeSource } from '../types.mjs';
import { normalizeText, diceSimilarity } from '../animetosho/releaseMatcher.mjs';

export const MIN_INTERNAL_TOKEN_LEN = 16;

const ORDINALS = { 2: '2nd', 3: '3rd' };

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

function hashKey(value = '') {
  return crypto.createHash('sha1').update(String(value)).digest('hex').slice(0, 24);
}

function decodeHtmlEntities(value = '') {
  return String(value)
    .replace(/&amp;/g, '&')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&apos;/g, "'")
    .replace(/&#x([0-9a-f]+);/gi, (_m, hex) => String.fromCodePoint(parseInt(hex, 16)))
    .replace(/&#(\d+);/g, (_m, dec) => String.fromCodePoint(parseInt(dec, 10)));
}

function stripTags(value = '') {
  return decodeHtmlEntities(String(value).replace(/<[^>]+>/g, ' '))
    .replace(/\s+/g, ' ')
    .trim();
}

/** Season markers embedded in provider titles ("Season 2", "2nd Season"). */
function seasonHint(title = '') {
  const text = String(title);
  const season = text.match(/\bseason\s*(\d{1,2})\b/i)
    || text.match(/\b(\d{1,2})(?:st|nd|rd|th)\s*season\b/i)
    || text.match(/\bpart\s*(\d{1,2})\b/i);
  return season ? Number(season[1]) || 0 : 0;
}

/** Keep only languages backed by a resolved source. */
function playableLanguages(languages = [], sources = []) {
  const kinds = new Set((sources || []).map((source) => source.audioKind));
  if (kinds.has('multi')) return languages;
  const filtered = (languages || []).filter((language) => kinds.has(language.id));
  return filtered.length > 0 ? filtered : languages;
}

function rankDownloadOptions(options = [], requested = 'sub') {
  const qualityScore = (quality) => {
    const num = Number(String(quality).replace(/\D/g, '')) || 0;
    if (num >= 1080) return 40;
    if (num >= 720) return 30;
    if (num >= 480) return 20;
    return 10;
  };
  return [...options].sort((a, b) => {
    const aAudio = a.audioKind === requested ? 1 : 0;
    const bAudio = b.audioKind === requested ? 1 : 0;
    if (aAudio !== bAudio) return bAudio - aAudio;
    return qualityScore(b.quality) - qualityScore(a.quality);
  });
}

export class AnimePaheProvider {
  constructor({
    baseUrl = 'https://animepahe.pw',
    resolverBaseUrl = '',
    resolverToken = '',
    enabled = false,
    timeoutMs = 40000,
    searchTimeoutMs = 15000,
    maxCandidates = 2,
    numbering = null,
    fetchImpl = fetch
  } = {}) {
    this.id = 'animepahe';
    this.displayName = 'AnimePahe';
    this.providerCode = 'ANIMEPAHE';
    this.isOptional = true;
    this.supportedMediaTypes = ['ANIME'];
    this.supportedAudio = ['sub', 'dub'];
    // Only probed when no direct source satisfies the requested audio yet.
    this.fillAudioOnly = true;

    this.baseUrl = String(baseUrl || '').trim().replace(/\/+$/, '');
    this.resolverBaseUrl = String(resolverBaseUrl || '').trim().replace(/\/+$/, '');
    this.resolverToken = String(resolverToken || '').trim();
    this.hasResolverToken = this.resolverToken.length >= MIN_INTERNAL_TOKEN_LEN;

    this.requestedEnabled = Boolean(enabled);
    this.enabled = this.requestedEnabled
      && this.baseUrl.length > 0
      && this.resolverBaseUrl.length > 0
      && this.hasResolverToken;

    this.timeoutMs = Math.max(10000, Number(timeoutMs) || 40000);
    this.searchTimeoutMs = Math.max(4000, Number(searchTimeoutMs) || 15000);
    this.maxCandidates = Math.max(1, Math.min(4, Number(maxCandidates) || 2));
    this.numbering = numbering;
    this.fetchImpl = fetchImpl;

    this.searchCache = new Map();
    this.episodeCache = new Map();
    this.cacheTtlMs = 5 * 60 * 1000;
    this.maxCacheEntries = 200;
  }

  get isConfigured() {
    return this.baseUrl.length > 0
      && this.resolverBaseUrl.length > 0
      && this.hasResolverToken;
  }

  headers() {
    return {
      Accept: 'application/json',
      'Content-Type': 'application/json',
      'X-Internal-Token': this.resolverToken
    };
  }

  cacheGet(map, key) {
    const entry = map.get(key);
    if (!entry) return null;
    if (Date.now() - entry.savedAt > this.cacheTtlMs) {
      map.delete(key);
      return null;
    }
    return entry.value;
  }

  cachePut(map, key, value) {
    if (map.size >= this.maxCacheEntries) {
      const oldest = [...map.entries()].sort((a, b) => a[1].savedAt - b[1].savedAt)[0];
      if (oldest) map.delete(oldest[0]);
    }
    map.set(key, { value, savedAt: Date.now() });
  }

  async postResolver(path, body, timeoutMs = this.timeoutMs) {
    const resp = await fetchWithTimeout(this.fetchImpl, `${this.resolverBaseUrl}${path}`, {
      method: 'POST',
      headers: this.headers(),
      body: JSON.stringify(body)
    }, timeoutMs);
    const text = await resp.text();
    let data = null;
    try { data = text ? JSON.parse(text) : null; } catch { data = null; }
    return { status: resp.status, ok: resp.ok, data, text };
  }

  /** Fetch a URL through the resolver browser (Cloudflare clearance + cookies). */
  async webHttp(url, { referer = `${this.baseUrl}/`, timeoutMs = this.searchTimeoutMs } = {}) {
    const resp = await this.postResolver('/api/web/http', { url, referer }, timeoutMs);
    if (!resp.ok || !resp.data) {
      return { ok: false, status: resp.status, data: null, message: resp.data?.detail || `resolver HTTP ${resp.status}` };
    }
    return {
      ok: true,
      status: Number(resp.data.status) || 0,
      text: String(resp.data.text || ''),
      contentType: String(resp.data.contentType || '')
    };
  }

  async webJson(url, options = {}) {
    const result = await this.webHttp(url, options);
    if (!result.ok) return { ok: false, data: null, message: result.message };
    const clean = String(result.text || '').replace(/^\uFEFF/, '').trim();
    try {
      return { ok: true, data: JSON.parse(clean) };
    } catch {
      return { ok: false, data: null, message: 'resolver did not return JSON' };
    }
  }

  async checkHealth() {
    if (!this.requestedEnabled) {
      return { healthy: false, configured: this.isConfigured, enabled: false, message: 'Disabled via ANIMEPAHE_ENABLED=false' };
    }
    if (!this.resolverBaseUrl || !this.hasResolverToken) {
      return { healthy: false, configured: false, enabled: false, message: 'ANIMEPAHE requires the AnimeTosho resolver (base URL + token).' };
    }
    const started = Date.now();
    try {
      const resp = await this.postResolver('/api/web/health', {}, 8000);
      const healthy = Boolean(resp.ok && resp.data?.browser);
      return {
        healthy,
        configured: true,
        enabled: true,
        latencyMs: Date.now() - started,
        message: healthy ? 'AnimePahe resolver healthy' : (resp.data?.error || `resolver HTTP ${resp.status}`)
      };
    } catch (err) {
      return {
        healthy: false,
        configured: true,
        enabled: true,
        latencyMs: Date.now() - started,
        message: err?.name === 'AbortError' ? 'AnimePahe health check timed out' : (err?.message || 'resolver unreachable')
      };
    }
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
      releaseYear: String(target.releaseYear || '').trim(),
      tmdbId: String(target.tmdbId || '').trim()
    };

    return {
      externalId: `animepahe:${encodeQuery(query)}`,
      title: query.titles[0],
      releaseYear: query.releaseYear,
      mediaType: 'ANIME',
      reason: 'SEARCH_QUERY'
    };
  }

  async searchAnime(title) {
    const key = String(title || '').toLowerCase();
    const cached = this.cacheGet(this.searchCache, key);
    if (cached) return cached;

    const url = `${this.baseUrl}/api?${new URLSearchParams({ m: 'search', q: title }).toString()}`;
    const result = await this.webJson(url);
    const items = Array.isArray(result.data)
      ? result.data
      : (Array.isArray(result.data?.data) ? result.data.data : []);
    const normalized = items
      .map((item) => ({
        session: String(item?.session || item?.id || ''),
        title: String(item?.title || '').trim(),
        year: String(item?.year || '').trim()
      }))
      .filter((item) => item.session && item.title);

    if (normalized.length > 0) this.cachePut(this.searchCache, key, normalized);
    return normalized;
  }

  async findAnime(query, season) {
    const titles = dedupeStrings([
      ...(query.titles || []),
      ...(Number(season) > 1
        ? (query.titles || []).map((title) => `${title} Season ${season}`)
        : [])
    ]).slice(0, 6);

    const collected = [];
    const seen = new Set();
    const results = await Promise.allSettled(titles.map((title) => this.searchAnime(title)));
    for (const result of results) {
      if (result.status !== 'fulfilled') continue;
      for (const item of result.value) {
        if (seen.has(item.session)) continue;
        seen.add(item.session);
        collected.push(item);
      }
    }

    const queryNorms = (query.titles || []).map((value) => normalizeText(value)).filter(Boolean);
    const scored = collected.map((item) => {
      const norm = normalizeText(item.title);
      let sim = 0;
      for (const queryNorm of queryNorms) {
        let candidate = diceSimilarity(queryNorm, norm);
        if (norm.includes(queryNorm)) candidate = Math.max(candidate, 0.8);
        sim = Math.max(sim, candidate);
      }
      const hint = seasonHint(item.title);
      // Prefer an entry explicitly scoped to the requested season; never let a
      // different explicit season outrank the base entry.
      if (Number(season) > 1 && hint === Number(season)) sim += 0.2;
      else if (hint > 0 && Number(season) > 0 && hint !== Number(season)) sim -= 0.3;
      return { item, sim };
    });

    return scored
      .filter((entry) => entry.sim >= 0.45)
      .sort((a, b) => b.sim - a.sim)
      .slice(0, 3)
      .map((entry) => entry.item);
  }

  async fetchEpisodes(session) {
    const cached = this.cacheGet(this.episodeCache, session);
    if (cached) return cached;

    const episodes = [];
    const started = Date.now();
    const maxPages = 12;
    let lastPage = 1;
    for (let page = 1; page <= Math.min(lastPage, maxPages); page += 1) {
      if (Date.now() - started > this.timeoutMs) break;
      const url = `${this.baseUrl}/api?${new URLSearchParams({
        m: 'release',
        id: session,
        sort: 'episode_asc',
        page: String(page)
      }).toString()}`;
      const result = await this.webJson(url);
      if (!result.ok) break;
      const data = result.data;
      lastPage = Number(data?.last_page || 1) || 1;
      const items = Array.isArray(data?.data) ? data.data : [];
      if (items.length === 0) break;
      for (const item of items) {
        const number = Number(item?.episode);
        const episodeSession = String(item?.session || '');
        if (!Number.isFinite(number) || number <= 0 || !episodeSession) continue;
        episodes.push({ episode: number, session: episodeSession });
      }
      if (page >= lastPage) break;
    }

    // A later page can re-list earlier episodes; keep the first occurrence.
    const deduped = [];
    const seen = new Set();
    for (const episode of episodes) {
      if (seen.has(episode.episode)) continue;
      seen.add(episode.episode);
      deduped.push(episode);
    }
    deduped.sort((a, b) => a.episode - b.episode);

    if (deduped.length > 0) this.cachePut(this.episodeCache, session, deduped);
    return deduped;
  }

  parseDownloadOptions(html = '') {
    const text = String(html);
    const anchors = [];
    const re = /<a\b[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/gi;
    let match;
    while ((match = re.exec(text))) {
      const href = decodeHtmlEntities(match[1]).trim();
      if (!/(pahe\.win|kwik\.(cx|si|cr)|pahe\.)/i.test(href)) continue;
      const label = stripTags(match[2]);
      const qualityMatch = label.match(/(\d{3,4})\s*p/i);
      const audioKind = /\b(eng|english)\b/i.test(label) ? 'dub' : 'sub';
      anchors.push({
        url: href,
        label,
        quality: qualityMatch ? `${qualityMatch[1]}p` : 'Auto',
        audioKind
      });
    }

    // The dropdown may render after hydration; fall back to any kwik/pahe link.
    if (anchors.length === 0) {
      const fallbackRe = /href="([^"]*(?:pahe\.win|kwik\.(?:cx|si|cr))[^"]*)"/gi;
      while ((match = fallbackRe.exec(text))) {
        anchors.push({
          url: decodeHtmlEntities(match[1]).trim(),
          label: '',
          quality: 'Auto',
          audioKind: 'sub'
        });
      }
    }

    const seen = new Set();
    return anchors.filter((option) => {
      if (!option.url || seen.has(option.url)) return false;
      seen.add(option.url);
      return true;
    });
  }

  async resolveKwik(url, referer) {
    const started = Date.now();
    try {
      const resp = await this.postResolver('/api/web/resolve', {
        url,
        referer,
        kind: 'kwik',
        clickDownload: true,
        waitMs: 8000
      }, this.timeoutMs);
      const data = resp.data;
      if (!resp.ok || !data?.directUrl) {
        return { ok: false, message: data?.detail || data?.error || `resolver HTTP ${resp.status}`, latencyMs: Date.now() - started };
      }
      return {
        ok: true,
        directUrl: String(data.directUrl),
        mimeType: String(data.mimeType || 'video/mp4'),
        kind: String(data.kind || ''),
        headers: data.headers && typeof data.headers === 'object' ? data.headers : {},
        latencyMs: Date.now() - started
      };
    } catch (err) {
      return {
        ok: false,
        message: err?.name === 'AbortError' ? 'kwik resolve timed out' : (err?.message || 'kwik resolve failed'),
        latencyMs: Date.now() - started
      };
    }
  }

  async resolveSources({ externalId = '', season = 1, episode = 1, audioPreference = 'sub' } = {}) {
    if (!this.enabled) {
      return {
        status: PLAYBACK_STATUS.PROVIDER_UNAVAILABLE,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'AnimePahe provider is disabled.'
      };
    }

    const key = String(externalId).startsWith('animepahe:')
      ? String(externalId).slice('animepahe:'.length)
      : '';
    const query = decodeQuery(key);
    if (!query || !Array.isArray(query.titles) || query.titles.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'AnimePahe query context expired; re-run the availability check.'
      };
    }

    const requested = String(audioPreference || 'sub').toLowerCase() === 'dub' ? 'dub' : 'sub';
    const candidates = this.numbering
      ? await this.numbering.episodeCandidates({ tmdbId: query.tmdbId, season, episode })
      : [Number(episode) || 0];
    const episodeNumbers = candidates.filter((num) => num > 0);
    if (episodeNumbers.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'AnimePahe needs a season/episode to search.'
      };
    }

    const matches = await this.findAnime(query, season);
    if (matches.length === 0) {
      return {
        status: PLAYBACK_STATUS.NO_PROVIDER_MATCH,
        sources: [], subtitles: [], languages: [], activeLanguageId: '',
        message: 'AnimePahe has no entry for this title.'
      };
    }

    const attempts = [];
    for (const anime of matches) {
      const episodes = await this.fetchEpisodes(anime.session);
      if (episodes.length === 0) continue;

      let chosen = null;
      for (const number of episodeNumbers) {
        const found = episodes.find((item) => item.episode === number);
        if (found) { chosen = found; break; }
      }
      if (!chosen) {
        attempts.push(`${anime.title}:no-episode(${episodeNumbers.slice(0, 2).join('/')})`);
        continue;
      }

      const playUrl = `${this.baseUrl}/play/${anime.session}/${chosen.session}`;
      const page = await this.webHttp(playUrl, { referer: `${this.baseUrl}/` });
      if (!page.ok) {
        attempts.push(`${anime.title}:play-page`);
        continue;
      }

      const options = this.parseDownloadOptions(page.text);
      if (options.length === 0) {
        attempts.push(`${anime.title}:no-download-links`);
        continue;
      }

      const ordered = dedupeOptions(rankDownloadOptions(options, requested)).slice(0, this.maxCandidates);
      const sources = [];
      for (const option of ordered) {
        if (sources.length >= this.maxCandidates) break;
        const resolved = await this.resolveKwik(option.url, playUrl);
        if (!resolved.ok || !resolved.directUrl) {
          attempts.push(`${anime.title}:${option.quality}:kwik`);
          continue;
        }
        const source = normalizeSource({
          provider: this.displayName,
          sourceProviderId: 'animepahe:kwik',
          uri: resolved.directUrl,
          quality: option.quality,
          audioLanguage: option.audioKind === 'dub' ? 'English Dub' : 'Japanese (Sub)',
          audioKind: option.audioKind,
          mimeType: resolved.mimeType || 'video/mp4',
          headers: resolved.headers && Object.keys(resolved.headers).length > 0
            ? resolved.headers
            : { Referer: playUrl },
          streamId: `animepahe:kwik:${hashKey(resolved.directUrl)}`
        });
        if (source && source.supported && !source.isDrmProtected) sources.push(source);
      }

      if (sources.length === 0) continue;

      const languages = [];
      const kinds = new Set(sources.map((source) => source.audioKind));
      if (kinds.has('dub') || kinds.has('multi')) languages.push({ id: 'dub', label: 'English Dub', languageCode: 'en', isDub: true });
      if (kinds.has('sub') || kinds.has('multi')) languages.push({ id: 'sub', label: 'Japanese (Sub)', languageCode: 'ja', isDub: false });
      const availableLanguages = playableLanguages(languages, sources);
      let activeLanguageId = availableLanguages.find((language) => language.id === requested)?.id
        || availableLanguages[0]?.id
        || '';

      return {
        status: PLAYBACK_STATUS.AVAILABLE,
        sources,
        subtitles: [],
        languages: availableLanguages,
        activeLanguageId,
        message: `AnimePahe ${sources[0].audioKind} ${sources[0].quality}`.trim()
      };
    }

    return {
      status: PLAYBACK_STATUS.NO_STREAM_FOUND,
      sources: [], subtitles: [], languages: [], activeLanguageId: '',
      message: `AnimePahe found no resolvable source (${attempts.slice(0, 2).join(', ') || 'no matching episode'}).`
    };
  }
}

function dedupeOptions(options = []) {
  const seen = new Set();
  return options.filter((option) => {
    if (!option?.url || seen.has(option.url)) return false;
    seen.add(option.url);
    return true;
  });
}

export { ORDINALS, seasonHint, rankDownloadOptions };
