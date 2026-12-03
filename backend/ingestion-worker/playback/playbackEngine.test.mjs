import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { createCineVaultBackend } from '../server.mjs';
import { PLAYBACK_STATUS } from './types.mjs';
import { MediaIdMatcher, selectUnambiguousMatch } from './mediaIdMatcher.mjs';
import { MovieBoxProvider } from './providers/movieBoxProvider.mjs';
import { MXPlayerProvider } from './providers/mxPlayerProvider.mjs';
import { AniFlowProvider } from './providers/aniFlowProvider.mjs';
import { HiAnimeProvider } from './providers/hiAnimeProvider.mjs';
import { MetadataEnrichmentProvider } from './providers/metadataEnrichmentProvider.mjs';

function makeJsonResponse(payload, status = 200, contentType = 'application/json') {
  const body = typeof payload === 'string' ? payload : JSON.stringify(payload);
  return new Response(body, {
    status,
    headers: { 'Content-Type': contentType }
  });
}

async function withRunningServer(backend, fn) {
  await new Promise((resolve) => backend.server.listen(0, '127.0.0.1', resolve));
  const { port } = backend.server.address();
  const baseUrl = `http://127.0.0.1:${port}`;
  try {
    return await fn(baseUrl);
  } finally {
    await new Promise((resolve) => backend.server.close(resolve));
  }
}

test('HTTP server exposes /health, /api/playback/health, and /api/playback/providers with fault isolation', async () => {
  const fetchMock = async (url) => {
    const u = String(url);
    if (u.startsWith('http://moviebox.local/health')) {
      return makeJsonResponse({ status: 'ok', version: '2.0' }, 200);
    }
    if (u.startsWith('http://mx.local/')) {
      return makeJsonResponse({ error: 'upstream timeout' }, 503);
    }
    if (u.startsWith('http://aniflow.local/')) {
      return makeJsonResponse({ ok: true }, 200);
    }
    return makeJsonResponse({}, 404);
  };

  const backend = await createCineVaultBackend({
    disableFirebase: true,
    fetchImpl: fetchMock,
    env: {
      TMDB_READ_TOKEN: 'test-token',
      MOVIEBOX_BASE_URL: 'http://moviebox.local',
      MXPLAYER_BASE_URL: 'http://mx.local',
      ANIFLOW_BASE_URL: 'http://aniflow.local',
      HIANIME_ENABLED: 'false'
    }
  });

  await withRunningServer(backend, async (baseUrl) => {
    const hRes = await fetch(`${baseUrl}/health`);
    assert.equal(hRes.status, 200);
    const hBody = await hRes.json();
    assert.equal(hBody.status, 'ok');
    assert.equal(hBody.playbackApi, true);
    assert.equal(hBody.providers.MOVIEBOX, true);
    assert.equal(hBody.providers.HIANIME, false);

    const phRes = await fetch(`${baseUrl}/api/playback/health`);
    assert.equal(phRes.status, 200);
    const phBody = await phRes.json();
    assert.equal(phBody.backendStatus, 'ok');
    assert.equal(phBody.status, 'healthy');
    assert.equal(phBody.healthyProviderCount, 2);
    const hiAnime = phBody.providers.find((p) => p.id === 'hianime');
    assert.equal(hiAnime.enabled, false);
    const tui = phBody.providers.find((p) => p.id === 'tui');
    assert.equal(tui.enabled, false);
    const mx = phBody.providers.find((p) => p.id === 'mxplayer');
    assert.equal(mx.healthy, false);

    const pRes = await fetch(`${baseUrl}/api/playback/providers`);
    assert.equal(pRes.status, 200);
    const pBody = await pRes.json();
    assert.equal(pBody.providers.length, 11);
    const jf = pBody.providers.find((p) => p.id === 'jellyfin');
    assert.equal(jf.enabled, false);
    const aniworld = pBody.providers.find((p) => p.id === 'aniworld');
    assert.ok(aniworld, 'aniworld provider must be registered');
    assert.equal(aniworld.enabled, false, 'aniworld must stay opt-in');
    const animetosho = pBody.providers.find((p) => p.id === 'animetosho');
    assert.ok(animetosho, 'animetosho provider must be registered');
    assert.equal(animetosho.enabled, false, 'animetosho must stay opt-in');

    const animepahe = pBody.providers.find((p) => p.id === 'animepahe');
    assert.ok(animepahe, 'animepahe provider must be registered');
    assert.equal(animepahe.enabled, false, 'animepahe is inert without the resolver');

    const nyaa = pBody.providers.find((p) => p.id === 'nyaa');
    assert.ok(nyaa, 'nyaa provider must be registered');
    assert.equal(nyaa.enabled, false, 'nyaa is inert without the torrent bridge');

    const torrentio = pBody.providers.find((p) => p.id === 'torrentio');
    assert.ok(torrentio, 'torrentio provider must be registered');
    assert.equal(torrentio.enabled, false, 'torrentio is inert without the torrent bridge');
  });
});

test('MovieBoxProvider resolves both moviebox-internal-api and Moviebox-API2 stream/caption schemas', async () => {
  // 1) moviebox-internal-api flow
  const internalFetch = async (url) => {
    const u = String(url);
    if (u.includes('/search?')) {
      return makeJsonResponse({
        items: [{ subjectId: 'mb-101', title: 'Inception', releaseDate: '2010-07-16', subjectType: 1 }]
      });
    }
    if (u.includes('/play-info-v2/mb-101')) {
      return makeJsonResponse({
        hasResource: true,
        streams: [
          {
            id: 's1',
            url: 'https://cdn.example.com/inception-1080p.m3u8',
            resolutions: '1080p',
            format: 'HLS',
            headers: { Referer: 'https://moviebox.local/' }
          }
        ],
        captions: [
          { id: 'c1', lan: 'en', lanName: 'English', url: 'https://cdn.example.com/en.vtt' }
        ]
      });
    }
    return makeJsonResponse({}, 404);
  };

  const mb1 = new MovieBoxProvider({ baseUrl: 'http://mb-internal.local', fetchImpl: internalFetch });
  const match = await mb1.matchMedia({ title: 'Inception', releaseYear: 2010, mediaType: 'MOVIE' }, {});
  assert.equal(match?.externalId, 'mb-101');
  const resolved1 = await mb1.resolveSources({ externalId: 'mb-101' });
  assert.equal(resolved1.status, PLAYBACK_STATUS.AVAILABLE);
  assert.equal(resolved1.sources[0].format, 'HLS');
  assert.equal(resolved1.sources[0].mimeType, 'application/x-mpegURL');
  assert.equal(resolved1.subtitles[0].language, 'en');

  // 2) Moviebox-API2 / faisaljs fallback route flow
  const api2Fetch = async (url) => {
    const u = String(url);
    if (u.includes('/play-info-v2/') || u.includes('/play-info/')) {
      return makeJsonResponse({ detail: 'not found' }, 404);
    }
    if (u.includes('/api/stream/mb-202/captions')) {
      return makeJsonResponse({
        captions: [{ lang: 'es', label: 'Spanish', url: 'https://cdn.example.com/es.vtt' }]
      });
    }
    if (u.includes('/api/stream/mb-202')) {
      return makeJsonResponse({
        downloads: [{ quality: '720p', url: 'https://cdn.example.com/movie-720p.mp4' }]
      });
    }
    return makeJsonResponse({}, 404);
  };

  const mb2 = new MovieBoxProvider({ baseUrl: 'http://mb-api2.local', fetchImpl: api2Fetch });
  const resolved2 = await mb2.resolveSources({ externalId: 'mb-202' });
  assert.equal(resolved2.status, PLAYBACK_STATUS.AVAILABLE);
  assert.equal(resolved2.sources[0].format, 'MP4');
  assert.equal(resolved2.sources[0].quality, '720p');
  assert.equal(resolved2.subtitles[0].language, 'es');
});

test('MovieBoxProvider accepts the flat /stream/{id} schema with signCookie headers', async () => {
  // moviebox-internal-api `/stream/{id}` returns a single flat object (not `streams: []`).
  const flatFetch = async (url) => {
    const u = String(url);
    if (u.includes('/play-info-v2/') || u.includes('/play-info/')) {
      return makeJsonResponse({ detail: 'not found' }, 404);
    }
    if (u.includes('/stream/mb-303')) {
      return makeJsonResponse({
        url: 'https://cdn.example.com/mb-303.m3u8',
        cookie: 'signCookie=abc123',
        duration: 5400,
        subtitles: [{ lan: 'en', lanName: 'English', url: 'https://cdn.example.com/mb-303.en.vtt' }],
        isHls: true,
        streamId: 'vid-303',
        qualityList: ['1080p'],
        referer: 'https://sportslive.wine',
        headers: {
          'User-Agent': 'ExoPlayerLib/2.19.1',
          Cookie: 'signCookie=abc123',
          Referer: 'https://sportslive.wine'
        }
      });
    }
    return makeJsonResponse({}, 404);
  };

  const provider = new MovieBoxProvider({ baseUrl: 'http://mb-internal.local', fetchImpl: flatFetch });
  const resolved = await provider.resolveSources({ externalId: 'mb-303' });
  assert.equal(resolved.status, PLAYBACK_STATUS.AVAILABLE);
  assert.equal(resolved.sources.length, 1);
  assert.equal(resolved.sources[0].uri, 'https://cdn.example.com/mb-303.m3u8');
  assert.equal(resolved.sources[0].format, 'HLS');
  assert.equal(resolved.sources[0].streamId, 'vid-303');
  assert.equal(resolved.sources[0].headers.Cookie, 'signCookie=abc123');
  assert.equal(resolved.sources[0].headers.Referer, 'https://sportslive.wine');
  assert.equal(resolved.subtitles[0].label, 'English');
});

test('MXPlayerProvider extracts non-DRM HLS/DASH streams and strictly rejects DRM or subscription titles', async () => {
  const fetchMock = async (url) => {
    const u = String(url);
    if (u.includes('id=mx-clear')) {
      return makeJsonResponse({
        stream: {
          hls: { high: 'https://mxcdn.example.com/clear-high.m3u8' },
          dash: { base: 'https://mxcdn.example.com/clear.mpd' },
          drmProtect: false
        }
      });
    }
    if (u.includes('id=mx-drm')) {
      return makeJsonResponse({
        stream: {
          widevine: { licenseUrl: 'https://drm.example.com/license' },
          drmProtect: true,
          hls: { high: 'https://mxcdn.example.com/protected.m3u8' }
        }
      });
    }
    if (u.includes('id=mx-paid')) {
      return makeJsonResponse({
        isPremium: true,
        entitlementRequired: true,
        stream: {}
      });
    }
    return makeJsonResponse({}, 404);
  };

  const mx = new MXPlayerProvider({ baseUrl: 'http://mx.local', fetchImpl: fetchMock });

  const clear = await mx.resolveSources({ externalId: 'mx-clear' });
  assert.equal(clear.status, PLAYBACK_STATUS.AVAILABLE);
  assert.equal(clear.sources.length, 2);
  assert.ok(clear.sources.some((s) => s.format === 'HLS'));
  assert.ok(clear.sources.some((s) => s.format === 'DASH'));

  const drm = await mx.resolveSources({ externalId: 'mx-drm' });
  assert.equal(drm.status, PLAYBACK_STATUS.DRM_PROTECTED);
  assert.equal(drm.sources.length, 0);

  const paid = await mx.resolveSources({ externalId: 'mx-paid' });
  assert.equal(paid.status, PLAYBACK_STATUS.AUTHENTICATION_REQUIRED);
  assert.equal(paid.sources.length, 0);
});

test('AniFlowProvider resolves AniList/MAL IDs and verifies #EXTM3U HLS manifest', async () => {
  const fetchMock = async (url) => {
    const u = String(url);
    if (u.includes('/m3u8/ani/154587/1/sub')) {
      return makeJsonResponse('#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-STREAM-INF:BANDWIDTH=2500000\nseg.m3u8', 200, 'application/vnd.apple.mpegurl');
    }
    if (u.includes('/m3u8/mal/52991/1/dub')) {
      return makeJsonResponse('<html>error not a playlist</html>', 200, 'text/html');
    }
    return makeJsonResponse({}, 404);
  };

  const af = new AniFlowProvider({ baseUrl: 'http://aniflow.local', fetchImpl: fetchMock });

  const matchAni = await af.matchMedia({ mediaType: 'ANIME' }, { anilistId: '154587' });
  assert.equal(matchAni?.externalId, 'ani:154587');

  const okRes = await af.resolveSources({ externalId: 'ani:154587', episode: 1, audioPreference: 'sub' });
  assert.equal(okRes.status, PLAYBACK_STATUS.AVAILABLE);
  assert.equal(okRes.sources[0].format, 'HLS');
  assert.equal(okRes.sources[0].audioLanguage, 'Japanese (Sub)');

  const badRes = await af.resolveSources({ externalId: 'mal:52991', episode: 1, audioPreference: 'dub' });
  assert.equal(badRes.status, PLAYBACK_STATUS.NO_STREAM_FOUND);
});

test('HiAnimeProvider stays disabled by default and extracts HLS + Referer + subtitles + introSkip when explicitly enabled', async () => {
  const disabledHi = new HiAnimeProvider({ baseUrl: 'http://hianime.local' });
  assert.equal(disabledHi.enabled, false);

  const fetchMock = async (url) => {
    const u = String(url);
    if (u.includes('/api/v1/hianime/search')) {
      return makeJsonResponse({
        data: { animes: [{ id: 'frieren-18542', name: 'Frieren: Beyond Journey\'s End' }] }
      });
    }
    if (u.includes('/api/v1/hianime/anime/frieren-18542/episodes')) {
      return makeJsonResponse({
        data: { episodes: [{ number: 1, episodeId: 'frieren-18542?ep=107257', title: 'The Journey\'s End' }] }
      });
    }
    if (u.includes('/api/v1/hianime/episode/sources')) {
      return makeJsonResponse({
        data: {
          headers: { Referer: 'https://megacloud.example/' },
          sources: [{ url: 'https://hls.example.com/master.m3u8', type: 'hls' }],
          tracks: [{ file: 'https://hls.example.com/en.vtt', label: 'English', kind: 'captions', default: true }],
          intro: { start: 90, end: 180 }
        }
      });
    }
    return makeJsonResponse({}, 404);
  };

  const hi = new HiAnimeProvider({ baseUrl: 'http://hianime.local', enabled: true, fetchImpl: fetchMock });
  assert.equal(hi.enabled, true);
  const match = await hi.matchMedia({ title: 'Frieren: Beyond Journey\'s End', mediaType: 'ANIME' }, {});
  assert.equal(match?.externalId, 'frieren-18542');

  const resolved = await hi.resolveSources({ externalId: 'frieren-18542', episode: 1, audioPreference: 'sub' });
  assert.equal(resolved.status, PLAYBACK_STATUS.AVAILABLE);
  assert.equal(resolved.sources[0].headers.Referer, 'https://megacloud.example/');
  assert.equal(resolved.sources[0].introSkip.startMs, 90000);
  assert.equal(resolved.sources[0].introSkip.endMs, 180000);
  assert.equal(resolved.subtitles[0].label, 'English');
});

test('PlaybackEngine HTTP endpoints handle unreleased rejection, Jikan MAL bridging, fault isolation, and series episodes', async () => {
  const fetchMock = async (url) => {
    const u = String(url);
    if (u.startsWith('http://moviebox.local/search')) {
      // Simulate MovieBox failing on anime so AniFlow takes over cleanly
      throw new Error('MovieBox connection refused');
    }
    if (u.startsWith('https://api.jikan.moe/v4/anime?')) {
      return makeJsonResponse({
        data: [{ mal_id: 52991, title: 'Sousou no Frieren', title_english: 'Frieren: Beyond Journey\'s End', year: 2023 }]
      });
    }
    if (u.startsWith('http://aniflow.local/m3u8/mal/52991/1/sub')) {
      return makeJsonResponse('#EXTM3U\n#EXT-X-VERSION:3\nchunklist.m3u8', 200, 'application/vnd.apple.mpegurl');
    }
    if (u.startsWith('http://moviebox.local/episodes/mb-series-9')) {
      return makeJsonResponse({
        seasons: [{ season: 1, episodes: [{ episode: 1, title: 'Pilot' }, { episode: 2, title: 'Second' }] }]
      });
    }
    return makeJsonResponse({}, 404);
  };

  const backend = await createCineVaultBackend({
    disableFirebase: true,
    fetchImpl: fetchMock,
    env: {
      MOVIEBOX_BASE_URL: 'http://moviebox.local',
      ANIFLOW_BASE_URL: 'http://aniflow.local'
    }
  });

  await withRunningServer(backend, async (baseUrl) => {
    // 1. Unreleased title short-circuits cleanly
    const unreleasedRes = await fetch(
      `${baseUrl}/api/playback/availability/future_movie?title=Future+Film&releaseDate=2029-12-25&mediaType=MOVIE`
    );
    assert.equal(unreleasedRes.status, 200);
    const unreleased = await unreleasedRes.json();
    assert.equal(unreleased.status, PLAYBACK_STATUS.NOT_RELEASED);
    assert.equal(unreleased.sources.length, 0);

    // 2. Anime bridges MAL ID via Jikan and resolves via AniFlow even while MovieBox throws
    const animeRes = await fetch(
      `${baseUrl}/api/playback/availability/anime_frieren?title=Frieren%3A+Beyond+Journey%27s+End&releaseYear=2023&mediaType=ANIME`
    );
    assert.equal(animeRes.status, 200);
    const anime = await animeRes.json();
    assert.equal(anime.status, PLAYBACK_STATUS.AVAILABLE);
    assert.equal(anime.provider, 'AniFlow');
    assert.equal(anime.sources.length, 1);
    assert.ok(anime.providerStatuses.some((p) => p.provider === 'moviebox' && p.status === PLAYBACK_STATUS.PROVIDER_UNAVAILABLE));

    // 3. Series seasons & episodes endpoints work cleanly
    const seasonsRes = await fetch(`${baseUrl}/api/playback/series/series_9/seasons?movieboxId=mb-series-9`);
    assert.equal(seasonsRes.status, 200);
    const seasonsBody = await seasonsRes.json();
    assert.equal(seasonsBody.seasons.length, 1);
    assert.equal(seasonsBody.seasons[0].episodeCount, 2);

    const epRes = await fetch(`${baseUrl}/api/playback/series/series_9/episodes?movieboxId=mb-series-9&season=1`);
    assert.equal(epRes.status, 200);
    const epBody = await epRes.json();
    assert.equal(epBody.seasons[0].episodes.length, 2);
  });
});

test('MediaIdMatcher rejects ambiguous or mismatched candidates strictly', () => {
  const target = { title: 'The Batman', releaseYear: 2022, mediaType: 'MOVIE' };

  const wrongYear = selectUnambiguousMatch('MOVIEBOX', target, [
    { id: '1', title: 'The Batman', releaseYear: 2004, mediaType: 'SERIES' }
  ]);
  assert.equal(wrongYear, null);

  const ambiguous = selectUnambiguousMatch('MOVIEBOX', target, [
    { id: 'a', title: 'The Batman', releaseYear: 2022, mediaType: 'MOVIE' },
    { id: 'b', title: 'The Batman', releaseYear: 2022, mediaType: 'MOVIE' }
  ]);
  assert.equal(ambiguous, null);

  const exact = selectUnambiguousMatch('MOVIEBOX', target, [
    { id: 'good', title: 'The Batman', releaseYear: 2022, mediaType: 'MOVIE' },
    { id: 'other', title: 'Batman Begins', releaseYear: 2005, mediaType: 'MOVIE' }
  ]);
  assert.equal(exact?.externalId, 'good');
});

test('MetadataEnrichmentProvider never returns playable video URLs', async () => {
  const fetchMock = async (url) => {
    if (String(url).includes('episodes')) {
      return makeJsonResponse({
        data: [{ mal_id: 1, title: 'Ep 1', aired: '2023-09-29' }]
      });
    }
    return makeJsonResponse({ data: [] });
  };
  const enrich = new MetadataEnrichmentProvider({ fetchImpl: fetchMock });
  const result = await enrich.fetchSupplementaryMetadata({ title: 'Frieren', mediaType: 'ANIME', malId: '52991' });
  assert.equal(result.episodes.length, 1);
  assert.equal(result.episodes[0].episodeNumber, 1);
  assert.equal(result.episodes[0].uri, undefined);
});
