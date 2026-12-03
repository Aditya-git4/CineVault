import test from 'node:test';
import assert from 'node:assert/strict';

import {
  TorrentioProvider,
  parseTorrentioStream,
  detectAudioLanguages,
  parseSizeMb,
  parseSeeders,
  isSeasonPack,
  audioLabelFor
} from './providers/torrentioProvider.mjs';

const TOKEN = 'test-internal-token-0123456789';
const HASH_A = 'a'.repeat(40);
const HASH_B = 'b'.repeat(40);
const HASH_C = 'c'.repeat(40);
const HASH_D = 'd'.repeat(40);
const HASH_E = 'e'.repeat(40);

function stream({
  hash = HASH_A,
  name = 'Torrentio\n1080p',
  title = '3 Idiots 2009 1080p BluRay x264 Hindi AAC',
  seeders = 50,
  size = '2.51 GB',
  indexer = 'ThePirateBay',
  fileIdx = 0,
  filename = ''
} = {}) {
  return {
    name,
    title: `${title}\n👤 ${seeders} 💾 ${size} ⚙️ ${indexer}`,
    infoHash: hash,
    fileIdx,
    behaviorHints: filename ? { filename } : {}
  };
}

function makeProvider({ fetchImpl, enabled = true } = {}) {
  return new TorrentioProvider({
    baseUrl: 'https://torrentio.test',
    enabled,
    torrentBridgeBaseUrl: 'http://bridge:8098',
    torrentBridgeToken: TOKEN,
    tmdbReadToken: 'tmdb-token',
    minSeeders: 1,
    maxSizeMb: 2800,
    fetchImpl
  });
}

test('Torrentio parses size, seeders, indexer, quality and file index', () => {
  assert.equal(parseSizeMb('👤 111 💾 2.51 GB ⚙️ ThePirateBay'), 2570.24);
  assert.equal(parseSizeMb('800 MB'), 800);
  assert.equal(parseSeeders('👤 111 💾 2.51 GB'), 111);
  assert.equal(parseSeeders('Seeders: 7'), 7);

  const parsed = parseTorrentioStream(stream({
    filename: '3.Idiots.2009.1080p.BluRay.x264.mkv',
    fileIdx: 3
  }), { originalLanguage: 'hi' });
  assert.equal(parsed.quality, '1080p');
  assert.equal(parsed.heightPx, 1080);
  assert.equal(parsed.seeders, 50);
  assert.equal(parsed.indexer, 'ThePirateBay');
  assert.equal(parsed.codec, 'x264');
  assert.equal(parsed.fileIdx, 3);
  assert.equal(parsed.extension, '.mkv');
  assert.deepEqual(parsed.audioLanguages, ['hi']);
  assert.equal(parsed.audioLanguage, 'Hindi');
});

test('Torrentio language detection keeps Hindi and English separate', () => {
  assert.deepEqual(detectAudioLanguages('Movie 2020 1080p Hindi AAC', 'hi'), ['hi']);
  assert.deepEqual(detectAudioLanguages('Movie 2020 1080p English DDP5.1', 'en'), ['en']);
  assert.deepEqual(detectAudioLanguages('Movie 2020 1080p Hindi + English Dual Audio', 'hi'), ['hi', 'en']);
  // A generic dual-audio release inherits the original language rather than
  // claiming an arbitrary pair.
  assert.deepEqual(detectAudioLanguages('Movie 2020 1080p Dual Audio', 'en'), ['en']);
  assert.equal(audioLabelFor(['hi', 'en']), 'Hindi + English');
});

test('Torrentio rejects invalid entries and season packs but accepts the request episode', () => {
  assert.equal(parseTorrentioStream({ infoHash: 'not-a-hash' }), null);
  assert.equal(isSeasonPack('Mirzapur S01 Complete 1080p', { season: 1, episode: 1 }), true);
  assert.equal(isSeasonPack('Mirzapur S01E01 1080p', { season: 1, episode: 1 }), false);
  assert.equal(isSeasonPack('Mirzapur S01E01-E05 1080p', { season: 1, episode: 1 }), false);
});

test('Torrentio matchMedia resolves an IMDb ID through TMDB', async () => {
  const calls = [];
  const provider = makeProvider({
    fetchImpl: async (url) => {
      calls.push(String(url));
      return {
        ok: true,
        json: async () => ({
          original_language: 'hi',
          external_ids: { imdb_id: 'tt1187043' }
        })
      };
    }
  });

  const match = await provider.matchMedia(
    { mediaId: 'tmdb_movie_20453', mediaType: 'MOVIE', title: '3 Idiots', tmdbId: '20453' },
    { tmdbId: '20453' }
  );
  assert.equal(match.externalId, 'movie:tt1187043');
  assert.match(calls[0], /api\.themoviedb\.org\/3\/movie\/20453/);
});

test('Torrentio resolves Hindi and English sources with a playable bridge URL', async () => {
  const payload = {
    streams: [
      stream({ hash: HASH_A, title: '3 Idiots 2009 1080p BluRay x264 Hindi AAC', seeders: 111, size: '2.51 GB', indexer: 'ThePirateBay' }),
      stream({ hash: HASH_B, title: '3 Idiots 2009 720p BluRay English x264', seeders: 40, size: '900 MB', indexer: 'YTS' }),
      // Excluded: 4K/oversized, zero-seed, CAM, duplicate hash.
      stream({ hash: HASH_C, name: 'Torrentio\n2160p', title: '3 Idiots 2009 2160p REMUX', seeders: 200, size: '24 GB', indexer: '1337x' }),
      stream({ hash: HASH_D, title: '3 Idiots 2009 1080p CAM Hindi', seeders: 90, size: '1.2 GB', indexer: 'TPB' }),
      stream({ hash: HASH_E, title: '3 Idiots 2009 1080p Hindi', seeders: 0, size: '1.5 GB', indexer: 'TPB' }),
      stream({ hash: HASH_A, title: '3 Idiots 2009 1080p BluRay x264 Hindi AAC', seeders: 111, size: '2.51 GB', indexer: 'ThePirateBay' })
    ]
  };

  const provider = makeProvider({
    fetchImpl: async (url) => {
      if (String(url).includes('themoviedb.org')) {
        return { ok: true, json: async () => ({ original_language: 'hi', external_ids: { imdb_id: 'tt1187043' } }) };
      }
      return { ok: true, json: async () => payload };
    }
  });

  const match = await provider.matchMedia(
    { mediaId: 'tmdb_movie_20453', mediaType: 'MOVIE', title: '3 Idiots', tmdbId: '20453' },
    { tmdbId: '20453' }
  );
  const result = await provider.resolveSources({
    externalId: match.externalId,
    mediaType: 'MOVIE',
    audioPreference: 'hi'
  });

  assert.equal(result.status, 'AVAILABLE');
  assert.equal(result.sources.length, 2);
  // Hindi is requested, so it must rank first.
  assert.equal(result.sources[0].audioLanguage, 'Hindi');
  assert.deepEqual(result.sources[0].audioLanguages, ['hi']);
  assert.deepEqual(result.languages.map((entry) => entry.id).sort(), ['en', 'hi']);
  assert.equal(result.sources[0].sourceProviderId, 'torrentio:torrent');
  assert.match(result.sources[0].uri, /\/api\/torrent\/stream\?/);
  assert.match(result.sources[0].uri, /fileIdx=0/);
  assert.ok(result.sources.every((source) => source.headers['X-Internal-Token'] === TOKEN));
  assert.ok(result.sources.every((source) => source.quality !== '4K'));
});

test('Torrentio auto audio prefers Hindi for an Indian original', async () => {
  const payload = {
    streams: [
      stream({ hash: HASH_A, title: 'Dangal 2016 1080p BluRay Hindi AAC', seeders: 80, size: '2.2 GB', indexer: 'ThePirateBay' }),
      stream({ hash: HASH_B, title: 'Dangal 2016 1080p BluRay English x264', seeders: 60, size: '2.0 GB', indexer: 'YTS' })
    ]
  };
  const provider = makeProvider({
    fetchImpl: async (url) => {
      if (String(url).includes('themoviedb.org')) {
        return { ok: true, json: async () => ({ original_language: 'hi', external_ids: { imdb_id: 'tt5074352' } }) };
      }
      return { ok: true, json: async () => payload };
    }
  });

  const match = await provider.matchMedia(
    { mediaId: 'tmdb_movie_39350', mediaType: 'MOVIE', title: 'Dangal', tmdbId: '39350' },
    { tmdbId: '39350' }
  );
  const result = await provider.resolveSources({
    externalId: match.externalId,
    mediaType: 'MOVIE',
    audioPreference: 'auto'
  });

  assert.equal(result.sources[0].audioLanguage, 'Hindi');
  assert.equal(result.activeLanguageId, 'hi');
});

test('Torrentio series lookup stays episode-scoped and rejects packs', async () => {
  const requested = [];
  const payload = {
    streams: [
      stream({ hash: HASH_A, title: 'Mirzapur S01E02 Hindi 1080p AMZN WEB-DL', seeders: 19, size: '1.1 GB', indexer: '1337x' }),
      stream({ hash: HASH_B, title: 'Mirzapur S01 Complete Hindi 1080p', seeders: 40, size: '9 GB', indexer: '1337x' })
    ]
  };
  const provider = makeProvider({
    fetchImpl: async (url) => {
      if (String(url).includes('themoviedb.org')) {
        return { ok: true, json: async () => ({ original_language: 'hi', external_ids: { imdb_id: 'tt6473300' } }) };
      }
      requested.push(String(url));
      return { ok: true, json: async () => payload };
    }
  });

  const match = await provider.matchMedia(
    { mediaId: 'tmdb_series_84105', mediaType: 'SERIES', title: 'Mirzapur', tmdbId: '84105' },
    { tmdbId: '84105' }
  );
  const result = await provider.resolveSources({
    externalId: match.externalId,
    mediaType: 'SERIES',
    season: 1,
    episode: 2,
    audioPreference: 'hi'
  });

  assert.ok(requested.some((url) => url.includes('/stream/series/tt6473300:1:2.json')));
  assert.equal(result.status, 'AVAILABLE');
  assert.equal(result.sources.length, 1);
  assert.match(result.sources[0].uri, /season=1/);
  assert.match(result.sources[0].uri, /episode=2/);
});

test('Torrentio reports a clear status when the bridge is not configured', async () => {
  const provider = new TorrentioProvider({
    baseUrl: 'https://torrentio.test',
    enabled: true,
    torrentBridgeBaseUrl: '',
    torrentBridgeToken: '',
    fetchImpl: async () => ({ ok: true, json: async () => ({ streams: [] }) })
  });
  const result = await provider.resolveSources({ externalId: 'movie:tt1' });
  assert.equal(result.status, 'PROVIDER_UNAVAILABLE');
  assert.match(result.message, /not configured/i);
});
