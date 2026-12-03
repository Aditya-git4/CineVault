import test from 'node:test';
import assert from 'node:assert/strict';

import { PlaybackEngine, rankSourcesByAudio } from './playbackEngine.mjs';

function source(overrides = {}) {
  return {
    provider: 'Torrentio',
    sourceProviderId: 'torrentio:torrent',
    uri: `https://bridge.example/${Math.random()}`,
    quality: '1080p',
    supported: true,
    isDrmProtected: false,
    audioKind: 'original',
    audioLanguages: [],
    ...overrides
  };
}

function stubProvider({ id = 'stub', sources = [], languages = [], fallbackOnly = false, onResolve } = {}) {
  return {
    id,
    displayName: id,
    providerCode: id.toUpperCase(),
    enabled: true,
    isConfigured: true,
    supportedMediaTypes: ['MOVIE', 'SERIES', 'ANIME'],
    supportedAudio: ['hi', 'en'],
    fallbackOnly,
    matchMedia: async () => ({ externalId: 'movie:tt1', reason: 'KNOWN_EXTERNAL_ID' }),
    resolveSources: async (request) => {
      if (onResolve) onResolve(request);
      return {
        status: 'AVAILABLE',
        sources,
        subtitles: [],
        languages,
        activeLanguageId: languages[0]?.id || '',
        message: null
      };
    }
  };
}

function engineWith(providers, ttl = 60_000) {
  return new PlaybackEngine({
    providers,
    idMatcher: { getKnownExternalIds: async () => ({}), saveConfirmedMapping: async () => {} },
    healthMonitor: null,
    resultCacheTtlMs: ttl
  });
}

test('language ranking puts the requested audio first and multi second', () => {
  const en = source({ audioLanguages: ['en'], audioLanguage: 'English' });
  const hi = source({ audioLanguages: ['hi'], audioLanguage: 'Hindi' });
  const dual = source({ audioLanguages: ['hi', 'en'], audioLanguage: 'Hindi + English', audioKind: 'multi' });

  assert.deepEqual(rankSourcesByAudio([en, dual, hi], 'hi').map((s) => s.audioLanguage), [
    'Hindi',
    'Hindi + English',
    'English'
  ]);
  assert.deepEqual(rankSourcesByAudio([hi, dual, en], 'en').map((s) => s.audioLanguage), [
    'English',
    'Hindi + English',
    'Hindi'
  ]);
});

test('engine reports requested language availability and builds language options', async () => {
  const hi = source({ audioLanguages: ['hi'], audioLanguage: 'Hindi', quality: '720p' });
  const en = source({ audioLanguages: ['en'], audioLanguage: 'English', quality: '1080p' });
  const engine = engineWith([
    stubProvider({
      sources: [en, hi],
      languages: [
        { id: 'hi', label: 'Hindi', languageCode: 'hi' },
        { id: 'en', label: 'English', languageCode: 'en' }
      ]
    })
  ]);

  const result = await engine.resolveSources({
    mediaId: 'tmdb_movie_1',
    mediaType: 'MOVIE',
    audioPreference: 'hi',
    title: '3 Idiots'
  });

  assert.equal(result.status, 'AVAILABLE');
  assert.equal(result.requestedAudio, 'hi');
  assert.equal(result.requestedAudioAvailable, true);
  assert.equal(result.sources[0].audioLanguage, 'Hindi');
  assert.deepEqual(result.languages.map((entry) => entry.id).sort(), ['en', 'hi']);
  assert.equal(result.activeLanguageId, 'hi');
});

test('an unknown-language multi release does not block a Hindi fallback provider', async () => {
  let fallbackCalls = 0;
  const multi = source({
    audioKind: 'multi',
    audioLanguages: ['en', 'fr'],
    audioLanguage: 'English + French'
  });
  const fallback = stubProvider({
    id: 'fallback',
    fallbackOnly: true,
    sources: [source({ audioLanguages: ['hi'], audioLanguage: 'Hindi' })],
    onResolve: () => { fallbackCalls += 1; }
  });
  const engine = engineWith([stubProvider({ id: 'primary', sources: [multi] }), fallback], 0);

  const result = await engine.resolveSources({
    mediaId: 'tmdb_movie_2',
    mediaType: 'MOVIE',
    audioPreference: 'hi'
  });

  assert.equal(fallbackCalls, 1, 'fallback must run because the multi file has no Hindi');
  assert.ok(result.sources.some((s) => s.audioLanguages.includes('hi')));
});

test('a dual-audio release listing Hindi skips the fallback provider', async () => {
  let fallbackCalls = 0;
  const dual = source({
    audioKind: 'multi',
    audioLanguages: ['hi', 'en'],
    audioLanguage: 'Hindi + English'
  });
  const fallback = stubProvider({
    id: 'fallback',
    fallbackOnly: true,
    sources: [source({ audioLanguages: ['en'] })],
    onResolve: () => { fallbackCalls += 1; }
  });
  const engine = engineWith([stubProvider({ id: 'primary', sources: [dual] }), fallback], 0);

  const result = await engine.resolveSources({
    mediaId: 'tmdb_movie_3',
    mediaType: 'MOVIE',
    audioPreference: 'hi'
  });

  assert.equal(fallbackCalls, 0);
  const skipped = result.providerStatuses.find((entry) => entry.provider === 'fallback');
  assert.equal(skipped.status, 'SKIPPED');
  assert.match(skipped.message, /Hindi/);
});

test('the success cache distinguishes Hindi from English requests', async () => {
  let calls = 0;
  const engine = engineWith([
    stubProvider({
      sources: [
        source({ audioLanguages: ['hi'], audioLanguage: 'Hindi' }),
        source({ audioLanguages: ['en'], audioLanguage: 'English' })
      ],
      onResolve: () => { calls += 1; }
    })
  ]);

  const base = { mediaId: 'tmdb_movie_4', mediaType: 'MOVIE', title: 'Dangal' };
  const hiFirst = await engine.resolveSources({ ...base, audioPreference: 'hi' });
  const enSecond = await engine.resolveSources({ ...base, audioPreference: 'en' });
  const hiAgain = await engine.resolveSources({ ...base, audioPreference: 'hi' });

  assert.notEqual(hiFirst.sources[0].audioLanguages[0], enSecond.sources[0].audioLanguages[0]);
  assert.equal(hiAgain.cacheHit, true);
  // hi, en, then a cache hit to hi.
  assert.equal(calls, 2);
});

test('engine passes the media type through to movie providers', async () => {
  let seen = '';
  const engine = engineWith([
    stubProvider({
      sources: [source()],
      onResolve: (request) => { seen = request.mediaType; }
    })
  ]);
  await engine.resolveSources({ mediaId: 'tmdb_series_9', mediaType: 'SERIES', season: 1, episode: 2, audioPreference: 'en' });
  assert.equal(seen, 'SERIES');
});
