import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';

import { createCineVaultBackend } from '../server.mjs';
import { AniWorldProvider } from './providers/aniWorldProvider.mjs';
import { PLAYBACK_STATUS } from './types.mjs';

const INTERNAL_SECRET = 'aniworld-test-internal-secret-1';

function startServer(handler) {
  return new Promise((resolve) => {
    const server = http.createServer(handler);
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, url: `http://127.0.0.1:${addr.port}` });
    });
  });
}

function json(res, status, payload) {
  res.writeHead(status, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify(payload));
}

/** Mock AniWorld sidecar mirroring backend/aniworld-provider/app.py. */
async function startMockAniWorld({ rejectToken = false } = {}) {
  const calls = { health: 0, search: 0, sources: 0, episodes: 0, token: '' };

  const instance = await startServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    calls.token = req.headers['x-internal-token'] || '';

    if (rejectToken || calls.token !== INTERNAL_SECRET) {
      return json(res, 401, { detail: 'invalid internal token' });
    }

    if (url.pathname === '/api/aniworld/health') {
      calls.health += 1;
      return json(res, 200, {
        status: 'healthy',
        ready: true,
        sites: ['aniworld', 'sto'],
        providers: [{ id: 'aniworld', healthy: true }]
      });
    }

    if (url.pathname === '/api/aniworld/search') {
      calls.search += 1;
      return json(res, 200, {
        items: [{
          externalId: 'aniworld_solo-leveling',
          title: 'Solo Leveling',
          posterUrl: 'https://aniworld.to/public/img/cover/solo-leveling.jpg',
          site: 'aniworld',
          mediaType: 'ANIME'
        }]
      });
    }

    if (url.pathname === '/api/aniworld/sources') {
      calls.sources += 1;
      calls.sourcesQuery = Object.fromEntries(url.searchParams.entries());
      return json(res, 200, {
        status: 'AVAILABLE',
        hoster: 'Vidoza',
        language: 'German Dub',
        sources: [{
          uri: 'https://vidoza.example/solo-leveling-s01e01.m3u8',
          quality: '1080p',
          audioLanguage: 'German Dub',
          provider: 'AniWorld',
          sourceProviderId: 'aniworld:aniworld:vidoza',
          headers: { Referer: 'https://aniworld.to/' },
          introSkip: { startSec: 12, endSec: 102 }
        }],
        subtitles: []
      });
    }

    if (url.pathname === '/api/aniworld/episodes') {
      calls.episodes += 1;
      return json(res, 200, {
        id: url.searchParams.get('id'),
        site: 'aniworld',
        seasons: [{
          seasonNumber: 1,
          label: 'Season 1',
          episodes: [
            { seasonNumber: 1, episodeNumber: 1, title: 'I Am Alone', episodeId: 'https://aniworld.to/anime/stream/solo-leveling/staffel-1/episode-1' },
            { seasonNumber: 1, episodeNumber: 2, title: 'Uncertainty', episodeId: 'https://aniworld.to/anime/stream/solo-leveling/staffel-1/episode-2' }
          ]
        }]
      });
    }

    return json(res, 404, { detail: 'not found' });
  });

  return { ...instance, calls };
}

test('AniWorldProvider stays disabled by default (opt-in only)', async () => {
  const provider = new AniWorldProvider({
    baseUrl: 'http://cinevault-aniworld-provider:8095',
    internalToken: INTERNAL_SECRET,
    enabled: false
  });
  assert.equal(provider.enabled, false);
  const health = await provider.checkHealth();
  assert.equal(health.healthy, false);
  assert.match(health.message, /ANIWORLD_PROVIDER_ENABLED=false/i);
});

test('AniWorldProvider never calls the sidecar without a strong internal token', async () => {
  const mock = await startMockAniWorld();
  try {
    const backend = await createCineVaultBackend({
      disableFirebase: true,
      env: {
        ANIWORLD_PROVIDER_ENABLED: 'true',
        ANIWORLD_PROVIDER_BASE_URL: mock.url,
        ANIWORLD_PROVIDER_INTERNAL_TOKEN: 'too-short'
      }
    });
    const api = await startServer(backend.handler);
    try {
      const health = await (await fetch(`${api.url}/api/playback/health`)).json();
      const entry = health.providers.find((p) => p.id === 'aniworld');
      assert.ok(entry, '/api/playback/health must report the aniworld provider');
      assert.equal(entry.enabled, false);
      assert.equal(entry.healthy, false);
      assert.match(entry.message, /at least 16 characters/i);
      assert.equal(mock.calls.health, 0, 'must not probe the sidecar with a weak token');
    } finally {
      api.server.close();
    }
  } finally {
    mock.server.close();
  }
});

test('AniWorldProvider resolves real streams end-to-end through PlaybackEngine', async () => {
  const mock = await startMockAniWorld();
  try {
    const backend = await createCineVaultBackend({
      disableFirebase: true,
      metadataEnrichment: { resolveMalIdViaJikan: async () => null },
      env: {
        ANIWORLD_PROVIDER_ENABLED: 'true',
        ANIWORLD_PROVIDER_BASE_URL: mock.url,
        ANIWORLD_PROVIDER_INTERNAL_TOKEN: INTERNAL_SECRET,
        REQUIRE_PLAYBACK_AUTH: 'false'
      }
    });
    const api = await startServer(backend.handler);
    try {
      const providers = (await (await fetch(`${api.url}/api/playback/providers`)).json()).providers;
      const aniworld = providers.find((p) => p.id === 'aniworld');
      assert.ok(aniworld, 'server.mjs must register the aniworld provider');
      assert.equal(aniworld.enabled, true);
      assert.equal(aniworld.configured, true);

      const avail = await (await fetch(
        `${api.url}/api/playback/availability/anilist_anime_1?title=Solo%20Leveling&mediaType=ANIME`
      )).json();

      assert.equal(avail.status, PLAYBACK_STATUS.AVAILABLE);
      assert.equal(mock.calls.token, INTERNAL_SECRET, 'adapter must send X-Internal-Token');
      assert.equal(mock.calls.sourcesQuery.season, '1');
      assert.equal(mock.calls.sourcesQuery.episode, '1');
      assert.equal(mock.calls.sourcesQuery.id, 'aniworld_solo-leveling');

      const source = avail.sources.find((s) => s.sourceProviderId === 'aniworld:aniworld:vidoza');
      assert.ok(source, 'normalized AniWorld source must be aggregated');
      assert.equal(source.format, 'HLS');
      assert.equal(source.supported, true);
      assert.equal(source.audioLanguage, 'German Dub');
      assert.equal(source.introSkip.startSec, 12);
      assert.equal(source.introSkip.endSec, 102);

      const status = avail.providerStatuses.find((p) => p.provider === 'aniworld');
      assert.equal(status.status, PLAYBACK_STATUS.AVAILABLE);

      // The explicit source route forwards the caller's dub/sub preference.
      const dub = await (await fetch(
        `${api.url}/api/playback/sources/anilist_anime_1?mediaType=ANIME&title=Solo%20Leveling&season=1&episode=1&audio=dub`
      )).json();
      assert.equal(dub.status, PLAYBACK_STATUS.AVAILABLE);
      assert.equal(mock.calls.sourcesQuery.audio, 'dub');
      assert.equal(dub.sources[0].audioLanguage, 'German Dub');
    } finally {
      api.server.close();
    }
  } finally {
    mock.server.close();
  }
});

test('AniWorld episode listing is reachable through the generic provider-code hint mapping', async () => {
  const mock = await startMockAniWorld();
  try {
    const backend = await createCineVaultBackend({
      disableFirebase: true,
      env: {
        ANIWORLD_PROVIDER_ENABLED: 'true',
        ANIWORLD_PROVIDER_BASE_URL: mock.url,
        ANIWORLD_PROVIDER_INTERNAL_TOKEN: INTERNAL_SECRET
      }
    });
    const api = await startServer(backend.handler);
    try {
      const res = await fetch(
        `${api.url}/api/playback/episodes/anilist_anime_1?mediaType=ANIME&aniworldId=aniworld_solo-leveling`
      );
      assert.equal(res.status, 200);
      const body = await res.json();
      assert.equal(body.provider, 'AniWorld');
      assert.equal(body.seasons.length, 1);
      assert.equal(body.seasons[0].episodes.length, 2);
      assert.equal(mock.calls.episodes, 1);
    } finally {
      api.server.close();
    }
  } finally {
    mock.server.close();
  }
});

test('A rejecting or offline sidecar never throws and never blocks other providers', async () => {
  const rejecting = await startMockAniWorld({ rejectToken: true });
  try {
    const backend = await createCineVaultBackend({
      disableFirebase: true,
      metadataEnrichment: { resolveMalIdViaJikan: async () => null },
      env: {
        ANIWORLD_PROVIDER_ENABLED: 'true',
        ANIWORLD_PROVIDER_BASE_URL: rejecting.url,
        ANIWORLD_PROVIDER_INTERNAL_TOKEN: INTERNAL_SECRET
      }
    });
    const api = await startServer(backend.handler);
    try {
      // Availability is probed BEFORE the health check, so the engine still
      // consults the provider and reports its per-provider failure.
      const availRes = await fetch(
        `${api.url}/api/playback/availability/anilist_anime_2?title=Unknown%20Show&mediaType=ANIME`
      );
      assert.equal(availRes.status, 200);
      const avail = await availRes.json();
      assert.notEqual(avail.status, PLAYBACK_STATUS.AVAILABLE);
      const status = avail.providerStatuses.find((p) => p.provider === 'aniworld');
      assert.ok(status, 'failed provider must still be reported per-provider');
      assert.equal(status.status, PLAYBACK_STATUS.NO_PROVIDER_MATCH);

      const health = await (await fetch(`${api.url}/api/playback/health`)).json();
      const entry = health.providers.find((p) => p.id === 'aniworld');
      assert.equal(entry.healthy, false);
      assert.equal(entry.authRequired, true);
    } finally {
      api.server.close();
    }
  } finally {
    rejecting.server.close();
  }
});
