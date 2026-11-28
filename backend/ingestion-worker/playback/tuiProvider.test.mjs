import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';

import { createCineVaultBackend } from '../server.mjs';
import { TuiProvider } from './providers/tuiProvider.mjs';
import { PLAYBACK_STATUS } from './types.mjs';

function startServer(handler) {
  return new Promise((resolve) => {
    const server = http.createServer(handler);
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, url: `http://127.0.0.1:${addr.port}` });
    });
  });
}

test('TuiProvider stays disabled by default when TUI_PROVIDER_ENABLED is false', async () => {
  const provider = new TuiProvider({
    baseUrl: 'http://127.0.0.1:8090',
    internalToken: 'secret',
    enabled: false
  });
  assert.equal(provider.enabled, false);
  const health = await provider.checkHealth();
  assert.equal(health.healthy, false);
  assert.equal(health.enabled, false);
  assert.match(health.message, /TUI_PROVIDER_ENABLED=false/i);
});

test('Node.js coordinator communicates with Rust /api/tui/* using X-Internal-Token and deduplicates MovieBox sources', async () => {
  const internalSecret = 'test-internal-secret-99';
  let sawExcludeMovieBox = false;
  let sawValidToken = false;

  // Mock Rust headless provider service
  const mockRust = await startServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    if (req.headers['x-internal-token'] !== internalSecret) {
      res.writeHead(401, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ error: 'Unauthorized internal service request.' }));
    }
    sawValidToken = true;

    if (url.pathname === '/api/tui/health') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({
        service: 'cinevault-tui-provider',
        status: 'healthy',
        configuredProviderCount: 2,
        healthyProviderCount: 2,
        providers: [
          { id: 'tui:moviebox', name: 'MovieBox-TUI (MovieBox)', configured: true, enabled: true, healthy: true },
          { id: 'tui:fourkhdhub', name: 'MovieBox-TUI (4KHDHub)', configured: true, enabled: true, healthy: true }
        ]
      }));
    }

    if (url.pathname === '/api/tui/sources') {
      if (url.searchParams.get('excludeMovieBox') === 'true') {
        sawExcludeMovieBox = true;
      }
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({
        mediaId: url.searchParams.get('mediaId') || 'tmdb_movie_27205',
        status: 'AVAILABLE',
        provider: 'MovieBox-TUI (4KHDHub)',
        sources: [
          // Duplicate MovieBox source — must be suppressed when primary MovieBox already succeeded
          {
            provider: 'MovieBox-TUI (MovieBox)',
            sourceProviderId: 'tui:moviebox',
            uri: 'https://cdn.moviebox.example/inception_1080.m3u8',
            format: 'HLS',
            quality: '1080p',
            audioLanguage: 'English',
            supported: true,
            isDrmProtected: false
          },
          // Distinct 4KHDHub source — must be preserved with exact attribution
          {
            provider: 'MovieBox-TUI (4KHDHub)',
            sourceProviderId: 'tui:fourkhdhub',
            uri: 'https://cdn.fourkhdhub.example/inception_4k.mp4',
            format: 'MP4',
            quality: '4K',
            audioLanguage: 'English',
            supported: true,
            isDrmProtected: false
          }
        ],
        subtitles: []
      }));
    }

    res.writeHead(404);
    res.end();
  });

  // Mock primary MovieBox FastAPI service
  const mockMovieBox = await startServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    if (url.pathname === '/health') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ status: 'ok' }));
    }
    if (url.pathname === '/search') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({
        items: [{ subjectId: 'mb_27205', title: 'Inception', releaseDate: '2010-07-16', subjectType: 1 }]
      }));
    }
    if (url.pathname === '/play-info-v2/mb_27205') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({
        streams: [{
          id: 'mb_st_1',
          url: 'https://cdn.moviebox.example/inception_1080.m3u8',
          quality: '1080p',
          format: 'HLS'
        }]
      }));
    }
    res.writeHead(404);
    res.end();
  });

  const backend = await createCineVaultBackend({
    disableFirebase: true,
    env: {
      MOVIEBOX_BASE_URL: mockMovieBox.url,
      TUI_PROVIDER_ENABLED: 'true',
      TUI_PROVIDER_BASE_URL: mockRust.url,
      TUI_PROVIDER_INTERNAL_TOKEN: internalSecret
    }
  });
  const api = await startServer(backend.handler);

  try {
    // 1. Health endpoint probes both MovieBox and optional Rust provider independently
    const healthRes = await fetch(`${api.url}/api/playback/health`);
    assert.equal(healthRes.status, 200);
    const health = await healthRes.json();
    assert.equal(health.status, 'healthy');
    assert.equal(sawValidToken, true);
    const tuiHealth = health.providers.find((p) => p.id === 'tui');
    assert.equal(tuiHealth.healthy, true);
    assert.equal(tuiHealth.subProviders.length, 2);

    // 2. Availability aggregates primary MovieBox + non-duplicate 4KHDHub, dropping duplicate tui:moviebox
    const availRes = await fetch(
      `${api.url}/api/playback/availability/tmdb_movie_27205?title=Inception&releaseYear=2010&mediaType=MOVIE`
    );
    assert.equal(availRes.status, 200);
    const avail = await availRes.json();
    assert.equal(avail.status, PLAYBACK_STATUS.AVAILABLE);
    assert.equal(sawExcludeMovieBox, true);
    assert.equal(avail.sources.length, 2);
    assert.equal(avail.sources.filter((s) => s.uri === 'https://cdn.moviebox.example/inception_1080.m3u8').length, 1);
    assert.equal(avail.sources.some((s) => s.sourceProviderId === 'tui:fourkhdhub'), true);
    assert.equal(avail.sources.some((s) => s.sourceProviderId === 'tui:moviebox'), false);
  } finally {
    api.server.close();
    mockRust.server.close();
    mockMovieBox.server.close();
  }
});

test('Failed Rust provider never disrupts MovieBox and is skipped after unhealthy check', async () => {
  let rustCalls = 0;
  const failingRust = await startServer((_req, res) => {
    rustCalls += 1;
    res.writeHead(500, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: 'Simulated Rust outage' }));
  });

  const healthyMovieBox = await startServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    if (url.pathname === '/health') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ status: 'ok' }));
    }
    if (url.pathname === '/search') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({
        items: [{ subjectId: 'mb_550', title: 'Fight Club', releaseDate: '1999-10-15', subjectType: 1 }]
      }));
    }
    if (url.pathname === '/play-info-v2/mb_550') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({
        streams: [{ id: 'mb_fc', url: 'https://cdn.moviebox.example/fightclub.mp4', quality: '1080p', format: 'MP4' }]
      }));
    }
    res.writeHead(404);
    res.end();
  });

  const backend = await createCineVaultBackend({
    disableFirebase: true,
    env: {
      MOVIEBOX_BASE_URL: healthyMovieBox.url,
      TUI_PROVIDER_ENABLED: 'true',
      TUI_PROVIDER_BASE_URL: failingRust.url
    }
  });
  const api = await startServer(backend.handler);

  try {
    // 1. Health monitor marks tui unhealthy while MovieBox remains healthy
    const h = await (await fetch(`${api.url}/api/playback/health`)).json();
    assert.equal(h.providers.find((p) => p.id === 'moviebox').healthy, true);
    assert.equal(h.providers.find((p) => p.id === 'tui').healthy, false);
    const callsAfterHealth = rustCalls;

    // 2. Playback availability skips unhealthy optional Rust provider and succeeds cleanly via MovieBox
    const avail = await (
      await fetch(`${api.url}/api/playback/availability/tmdb_movie_550?title=Fight%20Club&releaseYear=1999&mediaType=MOVIE`)
    ).json();
    assert.equal(avail.status, PLAYBACK_STATUS.AVAILABLE);
    assert.equal(avail.provider, 'MovieBox');
    assert.equal(rustCalls, callsAfterHealth, 'Unhealthy optional Rust provider should be skipped automatically');
  } finally {
    api.server.close();
    failingRust.server.close();
    healthyMovieBox.server.close();
  }
});
