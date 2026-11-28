/**
 * Supplementary Metadata Enrichment Provider (Jikan v4 + StreamX API).
 *
 * Strictly metadata-only:
 * - Bridges AniList/Title -> MyAnimeList (MAL) ID via Jikan v4 (https://api.jikan.moe/v4 or JIKAN_BASE_URL).
 * - Fetches supplementary artwork/episode metadata from StreamX (STREAMX_BASE_URL) when configured.
 * - NEVER returns video playback sources or treats trailer/image URLs as movie streams.
 */

import { fetchWithTimeout } from '../types.mjs';
import { extractYear, normalizeTitle } from '../mediaIdMatcher.mjs';

export class MetadataEnrichmentProvider {
  constructor({
    jikanBaseUrl = 'https://api.jikan.moe/v4',
    streamxBaseUrl = '',
    timeoutMs = 7000,
    fetchImpl = fetch
  } = {}) {
    this.jikanBaseUrl = String(jikanBaseUrl || 'https://api.jikan.moe/v4').trim().replace(/\/+$/, '');
    this.streamxBaseUrl = String(streamxBaseUrl || '').trim().replace(/\/+$/, '');
    this.timeoutMs = timeoutMs;
    this.fetchImpl = fetchImpl;
  }

  async resolveMalIdViaJikan({ title, releaseYear }) {
    if (!title) return '';
    try {
      const url = `${this.jikanBaseUrl}/anime?q=${encodeURIComponent(title)}&limit=5`;
      const resp = await fetchWithTimeout(this.fetchImpl, url, { method: 'GET' }, this.timeoutMs);
      if (!resp.ok) return '';
      const json = await resp.json();
      const items = Array.isArray(json?.data) ? json.data : [];
      const normTarget = normalizeTitle(title);
      const targetYear = extractYear(releaseYear);

      for (const item of items) {
        const titles = [item.title, item.title_english, item.title_japanese].map(normalizeTitle).filter(Boolean);
        const itemYear = Number(item.year || extractYear(item.aired?.from));
        const yearMatches = !targetYear || !itemYear || Math.abs(targetYear - itemYear) <= 1;
        if (titles.includes(normTarget) && yearMatches && item.mal_id) {
          return String(item.mal_id);
        }
      }
      return '';
    } catch {
      return '';
    }
  }

  async fetchSupplementaryMetadata({ title, mediaType, malId = '', tmdbId = '' }) {
    const enrichment = {
      sources: [],
      malId: malId || '',
      episodes: [],
      artwork: {}
    };

    if (String(mediaType || '').toUpperCase() === 'ANIME') {
      const resolvedMalId = malId || await this.resolveMalIdViaJikan({ title });
      if (resolvedMalId) {
        enrichment.malId = resolvedMalId;
        try {
          const epResp = await fetchWithTimeout(
            this.fetchImpl,
            `${this.jikanBaseUrl}/anime/${encodeURIComponent(resolvedMalId)}/episodes`,
            { method: 'GET' },
            this.timeoutMs
          );
          if (epResp.ok) {
            const epJson = await epResp.json();
            enrichment.episodes = (epJson?.data || []).slice(0, 50).map((e) => ({
              episodeNumber: Number(e.mal_id || 0),
              title: String(e.title || ''),
              airDate: String(e.aired || '').slice(0, 10),
              filler: Boolean(e.filler)
            }));
            enrichment.sources.push('Jikan');
          }
        } catch {
          // non-fatal
        }
      }
    }

    if (this.streamxBaseUrl && tmdbId) {
      try {
        const typePath = String(mediaType || '').toUpperCase() === 'SERIES' ? 'tv' : 'movie';
        const resp = await fetchWithTimeout(
          this.fetchImpl,
          `${this.streamxBaseUrl}/${typePath}/${encodeURIComponent(tmdbId)}`,
          { method: 'GET' },
          this.timeoutMs
        );
        if (resp.ok) {
          const data = await resp.json();
          enrichment.artwork = {
            logoUrl: String(data.logo || data.logoUrl || ''),
            backdropUrl: String(data.backdrop || data.backdropUrl || ''),
            posterUrl: String(data.poster || data.posterUrl || '')
          };
          enrichment.sources.push('StreamX');
        }
      } catch {
        // non-fatal
      }
    }

    return enrichment;
  }
}
