import test from 'node:test';
import assert from 'node:assert/strict';

import { EpisodeNumbering } from '../playback/episodeNumbering.mjs';
import { PlaybackEngine } from '../playback/playbackEngine.mjs';
import { parseNyaaFeed, buildMagnet } from '../playback/nyaa/rssClient.mjs';
import { NyaaProvider, episodeVariants } from '../playback/providers/nyaaProvider.mjs';
import { AnimePaheProvider } from '../playback/providers/animePaheProvider.mjs';

const TOKEN = 'test-internal-token-0123456789';

function nyalaRss(items) {
  const body = items.map((item) => `
    <item>
      <title>${item.title.replace(/&/g, '&amp;')}</title>
      <link>https://nyaa.si/download/${item.id}.torrent</link>
      <guid isPermaLink="true">https://nyaa.si/view/${item.id}</guid>
      <pubDate>Wed, 02 Dec 2026 10:00:00 -0000</pubDate>
      <nyaa:seeders>${item.seeders ?? 12}</nyaa:seeders>
      <nyaa:leechers>2</nyaa:leechers>
      <nyaa:downloads>40</nyaa:downloads>
      <nyaa:infoHash>${item.hash}</nyaa:infoHash>
      <nyaa:categoryId>1_2</nyaa:categoryId>
      <nyaa:category>Anime - English-translated</nyaa:category>
      <nyaa:size>${item.size ?? '1.3 GiB'}</nyaa:size>
      <nyaa:trusted>Yes</nyaa:trusted>
      <nyaa:remake>No</nyaa:remake>
      <description><![CDATA[<a href="https://nyaa.si/view/${item.id}">#${item.id}</a>]]></description>
    </item>`).join('');
  return `<rss xmlns:nyaa="https://nyaa.si/xmlns/nyaa" version="2.0"><channel>${body}</channel></rss>`;
}

test('Nyaa RSS parses hash, size and seeders and builds a magnet', () => {
  const xml = nyalaRss([
    { id: 1, title: '[SubsPlease] Sousou no Frieren - 05 (1080p)', hash: 'a'.repeat(40) }
  ]);
  const [item] = parseNyaaFeed(xml);
  assert.equal(item.infoHash, 'a'.repeat(40));
  assert.equal(item.seeders, 12);
  assert.equal(item.sizeLabel, '1.3 GiB');
  assert.match(item.magnet, /^magnet:\?xt=urn:btih:a{40}/);
  assert.match(item.magnet, /tr=udp%3A%2F%2Ftracker\.opentrackr\.org/);
});

test('magnet builder rejects malformed hashes', () => {
  assert.equal(buildMagnet({ infoHash: 'not-a-hash' }), '');
  assert.equal(buildMagnet({ infoHash: '' }), '');
  assert.match(buildMagnet({ infoHash: 'b'.repeat(40) }), /urn:btih:b{40}/);
});

test('episode variants cover unpadded and zero-padded queries', () => {
  assert.deepEqual(episodeVariants(7), ['7', '07', '007']);
  assert.deepEqual(episodeVariants(1163), ['1163']);
  assert.deepEqual(episodeVariants(0), []);
});

test('Nyaa provider resolves a sub release through the torrent bridge', async () => {
  const xml = nyalaRss([
    { id: 11, title: '[SubsPlease] Sousou no Frieren - 05 (1080p) [ABCD1234]', hash: 'c'.repeat(40) }
  ]);
  const provider = new NyaaProvider({
    enabled: true,
    torrentBridgeBaseUrl: 'http://cinevault-torrent-bridge:8098',
    torrentBridgeToken: TOKEN,
    fetchImpl: async () => ({ ok: true, text: async () => xml })
  });

  const match = await provider.matchMedia({ title: 'Frieren: Beyond Journey\'s End', mediaType: 'ANIME' });
  assert.ok(match?.externalId.startsWith('nyaa:'));

  const result = await provider.resolveSources({ externalId: match.externalId, season: 1, episode: 5, audioPreference: 'sub' });
  assert.equal(result.status, 'AVAILABLE');
  assert.equal(result.sources.length, 1);
  assert.equal(result.sources[0].sourceProviderId, 'nyaa:torrent');
  assert.equal(result.sources[0].audioKind, 'sub');
  assert.match(result.sources[0].uri, /\/api\/torrent\/stream\?magnet=/);
  assert.ok(result.languages.some((language) => language.id === 'sub'));
});

test('Nyaa provider advertises and returns dub when requested', async () => {
  const xml = nyalaRss([
    { id: 12, title: '[Yameii] Frieren - 05 [English Dub] [1080p]', hash: 'd'.repeat(40) }
  ]);
  const queries = [];
  const provider = new NyaaProvider({
    enabled: true,
    torrentBridgeBaseUrl: 'http://bridge:8098',
    torrentBridgeToken: TOKEN,
    fetchImpl: async (url) => {
      queries.push(String(url));
      return { ok: true, text: async () => xml };
    }
  });
  const match = await provider.matchMedia({ title: 'Frieren', mediaType: 'ANIME' });
  const result = await provider.resolveSources({ externalId: match.externalId, season: 1, episode: 5, audioPreference: 'dub' });
  assert.equal(result.status, 'AVAILABLE');
  assert.equal(result.sources[0].audioKind, 'dub');
  assert.equal(result.activeLanguageId, 'dub');
  // A dub preference must also search dub-tagged releases, not only rank them.
  assert.ok(queries.some((url) => /q=[^&]*dub/i.test(decodeURIComponent(url))), 'expected a dub-specific Nyaa query');
  assert.ok(queries.some((url) => /dual[ +]audio/i.test(decodeURIComponent(url.replace(/\+/g, ' ')))));
});

test('Nyaa advertises both audio kinds and keeps a source for each', async () => {
  const xml = nyalaRss([
    { id: 15, title: '[SubsPlease] Frieren - 05 (1080p)', hash: '1'.repeat(40) },
    { id: 16, title: '[Yameii] Frieren - 05 [English Dub] [1080p]', hash: '2'.repeat(40) }
  ]);
  const provider = new NyaaProvider({
    enabled: true,
    torrentBridgeBaseUrl: 'http://bridge:8098',
    torrentBridgeToken: TOKEN,
    maxCandidates: 2,
    fetchImpl: async () => ({ ok: true, text: async () => xml })
  });
  const match = await provider.matchMedia({ title: 'Frieren', mediaType: 'ANIME' });
  // Ask for sub first: the dub option must still be offered (and playable).
  const result = await provider.resolveSources({ externalId: match.externalId, season: 1, episode: 5, audioPreference: 'sub' });
  assert.equal(result.status, 'AVAILABLE');
  assert.equal(result.activeLanguageId, 'sub');
  assert.deepEqual(result.languages.map((language) => language.id).sort(), ['dub', 'sub']);
  assert.ok(result.sources.some((source) => source.audioKind === 'dub'));
  assert.ok(result.sources.some((source) => source.audioKind === 'sub'));
});

test('Nyaa searches precise SxxExx queries and matches a bare-range batch', async () => {
  const xml = nyalaRss([
    { id: 31, title: '[Raze] Overgeared - 01-10 (Dual-Audio) (Multi-Sub) x265 10bit 1080p', hash: '3'.repeat(40), seeders: 40 },
    { id: 32, title: '[Anime Time] Overgeared - S01E01 [1080p][Dual-Audio][Multi-Sub]', hash: '4'.repeat(40), seeders: 20 }
  ]);
  const queries = [];
  const provider = new NyaaProvider({
    enabled: true,
    torrentBridgeBaseUrl: 'http://bridge:8098',
    torrentBridgeToken: TOKEN,
    numbering: {
      episodeCandidates: async () => [1],
      absoluteEpisode: async () => 1
    },
    fetchImpl: async (url) => {
      queries.push(decodeURIComponent(String(url)));
      return { ok: true, text: async () => xml };
    }
  });
  const match = await provider.matchMedia({ title: 'Overgeared', mediaType: 'ANIME', tmdbId: '324502' });
  const result = await provider.resolveSources({ externalId: match.externalId, season: 1, episode: 1, audioPreference: 'sub' });
  assert.equal(result.status, 'AVAILABLE');
  // The explicit single episode outranks the 01-10 batch.
  assert.match(decodeURIComponent(result.sources[0].uri), /[?&]episode=1(&|$)/);
  assert.ok(
    queries.some((url) => /Overgeared S01E01/i.test(url.replace(/\+/g, ' '))),
    'expected a precise SxxExx query'
  );
});

test('Nyaa prefers the absolute episode over a seasonless relative match', async () => {
  const xml = nyalaRss([
    { id: 21, title: '[SubsPlease] One Piece - 07 (1080p)', hash: 'e'.repeat(40) },
    { id: 22, title: '[SubsPlease] One Piece - 1162 (1080p)', hash: 'f'.repeat(40) }
  ]);
  const numbering = {
    episodeCandidates: async () => [1162, 7, 1161, 1163],
    absoluteEpisode: async () => 1162
  };
  const provider = new NyaaProvider({
    enabled: true,
    torrentBridgeBaseUrl: 'http://bridge:8098',
    torrentBridgeToken: TOKEN,
    numbering,
    fetchImpl: async () => ({ ok: true, text: async () => xml })
  });

  const match = await provider.matchMedia({ title: 'One Piece', mediaType: 'ANIME', tmdbId: '37854' });
  const result = await provider.resolveSources({ externalId: match.externalId, season: 23, episode: 7, audioPreference: 'sub' });
  assert.equal(result.status, 'AVAILABLE');
  assert.match(decodeURIComponent(result.sources[0].uri), /[?&]episode=1162(&|$)/);
});

test('AnimePahe parses #pickDownload options and prefers the requested audio', async () => {
  const provider = new AnimePaheProvider({
    enabled: true,
    resolverBaseUrl: 'http://resolver:8097',
    resolverToken: TOKEN
  });

  const html = `
    <div id="pickDownload">
      <a class="dropdown-item" href="https://pahe.win/jpn1080">1080p (172MB) jpn</a>
      <a class="dropdown-item" href="https://pahe.win/eng1080">1080p (180MB) eng</a>
      <a class="dropdown-item" href="https://pahe.win/jpn720">720p (90MB) jpn</a>
      <a class="dropdown-item" href="https://kwik.cx/e/abcd">720p (95MB) eng</a>
    </div>`;

  const options = provider.parseDownloadOptions(html);
  assert.equal(options.length, 4);
  assert.equal(options.find((option) => option.url.includes('eng1080')).audioKind, 'dub');
  assert.equal(options.find((option) => option.url.includes('jpn1080')).quality, '1080p');

  // Stub the resolver: search -> episodes -> play page -> kwik resolve.
  provider.postResolver = async (path, body) => {
    if (path === '/api/web/http') {
      if (body.url.includes('m=search')) {
        return { ok: true, status: 200, data: { status: 200, text: JSON.stringify({ data: [{ session: 'anime-1', title: 'Frieren: Beyond Journey\'s End', year: 2023 }] }) } };
      }
      if (body.url.includes('m=release')) {
        return { ok: true, status: 200, data: { status: 200, text: JSON.stringify({ data: [{ episode: 5, session: 'ep-5' }], last_page: 1 }) } };
      }
      if (body.url.includes('/play/')) {
        return { ok: true, status: 200, data: { status: 200, text: html } };
      }
    }
    if (path === '/api/web/resolve') {
      return { ok: true, status: 200, data: { directUrl: 'https://cdn.kwik.cx/file/eng1080.mp4', mimeType: 'video/mp4', kind: 'file', headers: { Referer: body.referer } } };
    }
    return { ok: false, status: 404, data: null };
  };

  const match = await provider.matchMedia({ title: 'Frieren', originalTitle: 'Sousou no Frieren', mediaType: 'ANIME', tmdbId: '209867' });
  const result = await provider.resolveSources({ externalId: match.externalId, season: 1, episode: 5, audioPreference: 'dub' });

  assert.equal(result.status, 'AVAILABLE');
  assert.equal(result.sources[0].audioKind, 'dub');
  assert.equal(result.sources[0].sourceProviderId, 'animepahe:kwik');
  assert.equal(result.sources[0].quality, '1080p');
  assert.equal(result.activeLanguageId, 'dub');
});

test('Episode numbering converts TMDB seasons into absolute episode candidates', async () => {
  const numbering = new EpisodeNumbering({
    apiKey: 'test-key',
    fetchImpl: async () => ({
      ok: true,
      json: async () => ({
        seasons: [
          { season_number: 0, episode_count: 2 },
          { season_number: 1, episode_count: 24 },
          { season_number: 2, episode_count: 12 }
        ]
      })
    })
  });

  const candidates = await numbering.episodeCandidates({ tmdbId: '123', season: 2, episode: 5 });
  assert.deepEqual(candidates, [29, 5, 28, 30]);

  const seasonOne = await numbering.episodeCandidates({ tmdbId: '123', season: 1, episode: 5 });
  assert.deepEqual(seasonOne, [5]);

  assert.equal(await numbering.absoluteEpisode({ tmdbId: '', season: 2, episode: 5 }), null);
});

test('Episode numbering is inert without TMDB credentials', async () => {
  const numbering = new EpisodeNumbering({ fetchImpl: async () => { throw new Error('should not fetch'); } });
  assert.equal(numbering.enabled, false);
  assert.deepEqual(await numbering.episodeCandidates({ tmdbId: '1', season: 3, episode: 7 }), [7]);
});

test('aggregate failure messages name every failing provider', () => {
  const engine = Object.create(PlaybackEngine.prototype);
  const statuses = [
    { name: 'AnimeTosho', status: 'NO_STREAM_FOUND', message: 'No AnimeTosho release matched this title/episode.' },
    { name: 'Nyaa', status: 'NO_STREAM_FOUND', message: 'Nyaa found releases but none could be turned into a stream.' }
  ];
  const message = engine.aggregateFailureMessage(statuses, 'NO_STREAM_FOUND');
  assert.match(message, /AnimeTosho: No AnimeTosho release/);
  assert.match(message, /Nyaa: Nyaa found releases/);
});

test('dual-audio does not stop a dub-specific provider from running', () => {
  const engine = Object.create(PlaybackEngine.prototype);
  const multi = [{ sourceProviderId: 'animetosho:torrent', audioKind: 'multi' }];
  // A dual-audio MKV contains English audio but starts on Japanese, so it must
  // not prevent a provider from looking for an explicit dub release.
  assert.equal(engine.shouldSkipProvider({ fallbackOnly: true }, multi, 'dub'), false);
  // For sub it is a valid match, so the fallback is not needed.
  assert.equal(engine.shouldSkipProvider({ fallbackOnly: true }, multi, 'sub'), true);
});

test('Nyaa stops after precise queries when both audio kinds already match', async () => {
  const xml = nyalaRss([
    { id: 41, title: '[SubsPlease] Frieren - 05 (1080p)', hash: '5'.repeat(40) },
    { id: 42, title: '[Yameii] Frieren - 05 [English Dub] [1080p]', hash: '6'.repeat(40) }
  ]);
  const queries = [];
  const provider = new NyaaProvider({
    enabled: true,
    torrentBridgeBaseUrl: 'http://bridge:8098',
    torrentBridgeToken: TOKEN,
    fetchImpl: async (url) => {
      queries.push(decodeURIComponent(String(url).replace(/\+/g, ' ')));
      return { ok: true, text: async () => xml };
    }
  });
  const match = await provider.matchMedia({ title: 'Frieren', mediaType: 'ANIME' });
  const result = await provider.resolveSources({ externalId: match.externalId, season: 1, episode: 5, audioPreference: 'sub' });

  assert.equal(result.status, 'AVAILABLE');
  assert.deepEqual(result.languages.map((language) => language.id).sort(), ['dub', 'sub']);
  // Only the precise SxxExx/dub/dual-audio phase should have run.
  assert.ok(queries.length <= 8, `expected the precise phase only, got ${queries.length} queries`);
  assert.ok(queries.some((url) => /S01E05/i.test(url)), 'expected a precise SxxExx query');
  assert.ok(!queries.some((url) => /Frieren 5$/i.test(url)), 'loose numeric query should be skipped');
});

test('Nyaa falls through to the loose phase when precise queries miss', async () => {
  const xml = nyalaRss([
    { id: 43, title: '[SubsPlease] Frieren - 05 (1080p)', hash: '7'.repeat(40) }
  ]);
  const queries = [];
  const provider = new NyaaProvider({
    enabled: true,
    torrentBridgeBaseUrl: 'http://bridge:8098',
    torrentBridgeToken: TOKEN,
    fetchImpl: async (url) => {
      queries.push(decodeURIComponent(String(url).replace(/\+/g, ' ')));
      return { ok: true, text: async () => xml };
    }
  });
  const match = await provider.matchMedia({ title: 'Frieren', mediaType: 'ANIME' });
  const result = await provider.resolveSources({ externalId: match.externalId, season: 1, episode: 5, audioPreference: 'sub' });
  assert.equal(result.status, 'AVAILABLE');
  assert.ok(queries.length > 8, `expected the loose phase to run, got ${queries.length} queries`);
});

test('playback engine reuses a successful resolution for repeat opens', async () => {
  let resolveCalls = 0;
  const provider = {
    id: 'stub',
    displayName: 'Stub',
    providerCode: 'STUB',
    enabled: true,
    isConfigured: true,
    supportedMediaTypes: ['ANIME'],
    supportedAudio: ['sub'],
    matchMedia: async () => ({ externalId: 'stub-1', reason: 'KNOWN_EXTERNAL_ID' }),
    resolveSources: async () => {
      resolveCalls += 1;
      return {
        status: 'AVAILABLE',
        sources: [{
          provider: 'Stub',
          sourceProviderId: 'stub:ddl',
          uri: 'https://cdn.example.com/ep1.m3u8',
          audioKind: 'sub',
          supported: true,
          isDrmProtected: false
        }],
        languages: [{ id: 'sub', label: 'Japanese (Sub)' }],
        activeLanguageId: 'sub'
      };
    }
  };
  const engine = new PlaybackEngine({
    providers: [provider],
    idMatcher: { getKnownExternalIds: async () => ({}), saveConfirmedMapping: async () => {} },
    healthMonitor: null,
    resultCacheTtlMs: 60_000
  });
  const request = { mediaId: 'anime_1', mediaType: 'ANIME', season: 1, episode: 1, audioPreference: 'sub', title: 'Frieren' };
  const first = await engine.resolveSources(request);
  const second = await engine.resolveSources(request);
  assert.equal(first.status, 'AVAILABLE');
  assert.equal(second.status, 'AVAILABLE');
  assert.equal(second.cacheHit, true);
  assert.equal(resolveCalls, 1, 'provider should only resolve once inside the cache window');
});

test('engine records why an optional provider was skipped', async () => {
  let fallbackCalls = 0;
  const primary = {
    id: 'primary',
    displayName: 'Primary',
    providerCode: 'PRIMARY',
    enabled: true,
    isConfigured: true,
    supportedMediaTypes: ['ANIME'],
    supportedAudio: ['dub'],
    matchMedia: async () => ({ externalId: 'primary-1', reason: 'KNOWN_EXTERNAL_ID' }),
    resolveSources: async () => ({
      status: 'AVAILABLE',
      sources: [{
        provider: 'Primary',
        sourceProviderId: 'primary:ddl',
        uri: 'https://cdn.example.com/dub.m3u8',
        audioKind: 'dub',
        supported: true,
        isDrmProtected: false
      }],
      languages: [{ id: 'dub', label: 'English Dub', isDub: true }],
      activeLanguageId: 'dub'
    })
  };
  const fallback = {
    id: 'fallback',
    displayName: 'Fallback',
    providerCode: 'FALLBACK',
    enabled: true,
    isConfigured: true,
    supportedMediaTypes: ['ANIME'],
    supportedAudio: ['dub'],
    fallbackOnly: true,
    matchMedia: async () => { fallbackCalls += 1; return null; },
    resolveSources: async () => { fallbackCalls += 1; return { status: 'NO_STREAM_FOUND', sources: [] }; }
  };
  const engine = new PlaybackEngine({
    providers: [primary, fallback],
    idMatcher: { getKnownExternalIds: async () => ({}), saveConfirmedMapping: async () => {} },
    healthMonitor: null,
    resultCacheTtlMs: 0
  });
  const result = await engine.resolveSources({ mediaId: 'anime_2', mediaType: 'ANIME', season: 1, episode: 1, audioPreference: 'dub', title: 'Frieren' });
  assert.equal(result.status, 'AVAILABLE');
  assert.equal(fallbackCalls, 0);
  const skipped = result.providerStatuses.find((entry) => entry.provider === 'fallback');
  assert.ok(skipped, 'skipped provider must be reported');
  assert.equal(skipped.status, 'SKIPPED');
  assert.equal(skipped.skipped, true);
  assert.match(skipped.message, /already provide dub/);
});

test('optional providers are skipped only when playback is already satisfied', () => {
  const engine = Object.create(PlaybackEngine.prototype);
  const subDdl = [{ sourceProviderId: 'animetosho:gofile', audioKind: 'sub' }];
  const dubDdl = [{ sourceProviderId: 'animetosho:gofile', audioKind: 'dub' }];
  const subTorrent = [{ sourceProviderId: 'animetosho:torrent', audioKind: 'sub' }];

  // AnimePahe only fills missing audio or replaces a torrent with DDL.
  assert.equal(engine.shouldSkipProvider({ fillAudioOnly: true }, subDdl, 'sub'), true);
  assert.equal(engine.shouldSkipProvider({ fillAudioOnly: true }, subDdl, 'dub'), false);
  assert.equal(engine.shouldSkipProvider({ fillAudioOnly: true }, subTorrent, 'sub'), false);

  // Nyaa is a last resort.
  assert.equal(engine.shouldSkipProvider({ fallbackOnly: true }, subDdl, 'sub'), true);
  assert.equal(engine.shouldSkipProvider({ fallbackOnly: true }, subDdl, 'dub'), false);
  assert.equal(engine.shouldSkipProvider({ fallbackOnly: true }, [], 'sub'), false);

  // Existing providers carry neither flag and are never skipped.
  assert.equal(engine.shouldSkipProvider({}, dubDdl, 'dub'), false);
  assert.equal(engine.shouldSkipProvider({}, subDdl, 'sub'), false);
});
