import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';

import { createCineVaultBackend } from '../server.mjs';
import { PlaybackRelay, isHlsTarget, requestOrigin, rewriteHlsPlaylist } from './relay.mjs';
import { normalizeSource, PLAYBACK_STATUS } from './types.mjs';

const SECRET = 'relay-test-internal-secret-1234';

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

test('HLS detection covers content-type and .m3u8 paths', () => {
  assert.equal(isHlsTarget('https://cdn.example/a/b.m3u8'), true);
  assert.equal(isHlsTarget('https://cdn.example/a/b.mp4', 'application/vnd.apple.mpegurl'), true);
  assert.equal(isHlsTarget('https://cdn.example/a/b.mp4', 'video/mp4'), false);
});

test('rewriteHlsPlaylist re-signs variants, keys and segments', () => {
  const playlist = [
    '#EXTM3U',
    '#EXT-X-KEY:METHOD=AES-128,URI="keys/k1.bin"',
    '#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720',
    'v0/index.m3u8',
    'https://other.cdn/seg-1.ts',
    '#EXT-X-ENDLIST'
  ].join('\n');

  const out = rewriteHlsPlaylist(playlist, 'https://cdn.example/hls/master.m3u8', (u) => `SIGNED(${u})`);

  assert.match(out, /URI="SIGNED\(https:\/\/cdn\.example\/hls\/keys\/k1\.bin\)"/);
  assert.match(out, /SIGNED\(https:\/\/cdn\.example\/hls\/v0\/index\.m3u8\)/);
  assert.match(out, /SIGNED\(https:\/\/other\.cdn\/seg-1\.ts\)/);
  assert.doesNotMatch(out, /URI="keys\/k1\.bin"/);
  assert.doesNotMatch(out, /^v0\/index\.m3u8$/m);
});

test('requestOrigin prefers proxy headers and falls back to PUBLIC_BASE_URL', () => {
  assert.equal(
    requestOrigin({ headers: { host: 'cinevault-backend:8080' } }, 'https://tunnel.example'),
    'https://tunnel.example'
  );
  assert.equal(
    requestOrigin({ headers: { host: 'peoples.trycloudflare.com', 'x-forwarded-proto': 'https' } }, 'https://stale.example'),
    'https://peoples.trycloudflare.com'
  );
  assert.equal(requestOrigin({ headers: { host: '127.0.0.1:1234' } }), 'http://127.0.0.1:1234');
});

test('relay signatures verify, expire and reject tampering', () => {
  const relay = new PlaybackRelay({
    secret: SECRET,
    sidecarBaseUrl: 'http://sidecar:8095',
    internalToken: SECRET
  });
  const target = 'https://cdn.example/hls/master.m3u8?token=abc';
  const path = relay.signPath(target);
  const params = new URLSearchParams(path.split('?')[1]);

  assert.equal(relay.verify(params.get('u'), params.get('e'), params.get('s')), target);
  assert.equal(relay.verify(params.get('u'), params.get('e'), 'deadbeef'), null);
  assert.equal(relay.verify(params.get('u'), '1', params.get('s')), null);

  const expired = new PlaybackRelay({
    secret: SECRET,
    sidecarBaseUrl: 'http://sidecar:8095',
    internalToken: SECRET,
    ttlSec: 60
  });
  // Sign, then verify with an expiration in the past by rebuilding the payload.
  const pastPath = expired.signPath(target);
  const past = new URLSearchParams(pastPath.split('?')[1]);
  assert.equal(expired.verify(past.get('u'), '1000', past.get('s')), null);
});

test('backend wraps AniWorld sources and serves rewritten HLS through the relay', async () => {
  const fetchCalls = [];

  const sidecar = await startServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    if (url.pathname !== '/api/aniworld/fetch') return json(res, 404, { detail: 'not found' });

    fetchCalls.push({
      token: req.headers['x-internal-token'] || '',
      target: url.searchParams.get('url') || ''
    });
    res.writeHead(200, {
      'Content-Type': 'application/vnd.apple.mpegurl',
      'X-Upstream-Url': 'https://cdn.example/redirected/master.m3u8'
    });
    res.end([
      '#EXTM3U',
      '#EXT-X-KEY:METHOD=AES-128,URI="keys/k1.bin"',
      '#EXT-X-STREAM-INF:BANDWIDTH=800000',
      'v0/index.m3u8',
      '#EXT-X-ENDLIST'
    ].join('\n'));
  });

  const rawUri = 'https://voe.example/ip-bound/master.m3u8?token=abc';
  const fakeProvider = {
    id: 'aniworld',
    displayName: 'AniWorld',
    providerCode: 'ANIWORLD',
    isOptional: true,
    enabled: true,
    isConfigured: true,
    supportedMediaTypes: ['ANIME'],
    async checkHealth() {
      return { healthy: true, configured: true, enabled: true };
    },
    async matchMedia() {
      return { externalId: 'aniworld_solo-leveling', reason: 'KNOWN_EXTERNAL_ID' };
    },
    async resolveSources() {
      return {
        status: PLAYBACK_STATUS.AVAILABLE,
        sources: [normalizeSource({
          uri: rawUri,
          provider: 'AniWorld',
          sourceProviderId: 'aniworld:aniworld:voe',
          quality: 'Auto',
          headers: { Referer: 'https://aniworld.to/' }
        })],
        subtitles: []
      };
    }
  };

  const backend = await createCineVaultBackend({
    disableFirebase: true,
    providers: [fakeProvider],
    env: {
      ANIWORLD_PROVIDER_BASE_URL: sidecar.url,
      ANIWORLD_PROVIDER_INTERNAL_TOKEN: SECRET,
      REQUIRE_PLAYBACK_AUTH: 'false'
    }
  });
  const api = await startServer(backend.handler);

  try {
    const res = await fetch(
      `${api.url}/api/playback/sources/anilist_anime_1?mediaType=ANIME&title=Solo%20Leveling&season=1&episode=1`
    );
    assert.equal(res.status, 200);
    const body = await res.json();

    assert.equal(body.status, PLAYBACK_STATUS.AVAILABLE);
    assert.equal(body.sources.length, 1);
    const relayed = body.sources[0];
    assert.match(relayed.uri, /\/api\/playback\/relay\?e=\d+&s=[^&]+&u=/);
    assert.equal(relayed.relayed, true);
    assert.deepEqual(relayed.headers, {}, 'raw referer must not be sent to the phone');

    const manifestRes = await fetch(relayed.uri);
    assert.equal(manifestRes.status, 200);
    assert.match(manifestRes.headers.get('content-type') || '', /mpegurl/i);
    const manifest = await manifestRes.text();

    assert.equal(fetchCalls.length, 1);
    assert.equal(fetchCalls[0].token, SECRET);
    assert.equal(fetchCalls[0].target, rawUri);

    const origin = relayed.uri.slice(0, relayed.uri.indexOf('/api/playback/relay'));
    const encodedOrigin = origin.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    assert.match(manifest, new RegExp(`URI="${encodedOrigin}\\/api\\/playback\\/relay\\?`));
    const decoded = [...manifest.matchAll(/[?&]u=([A-Za-z0-9_-]+)/g)]
      .map((m) => Buffer.from(m[1], 'base64url').toString('utf8'));
    assert.ok(decoded.includes('https://cdn.example/redirected/v0/index.m3u8'));
    assert.ok(decoded.includes('https://cdn.example/redirected/keys/k1.bin'));
    assert.doesNotMatch(manifest, /v0\/index\.m3u8/);
    assert.doesNotMatch(manifest, /keys\/k1\.bin/);

    const tampered = relayed.uri.replace(/s=[^&]+/, 's=deadbeef');
    const tamperedRes = await fetch(tampered);
    assert.equal(tamperedRes.status, 403);
  } finally {
    api.server.close();
    sidecar.server.close();
  }
});

test('relay routes AnimeTosho DDL through the resolver and torrents through the bridge', async () => {
  const resolverCalls = [];
  const bridgeCalls = [];

  const resolver = await startServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    if (url.pathname !== '/api/animetosho/fetch') return json(res, 404, { detail: 'not found' });
    resolverCalls.push({
      token: req.headers['x-internal-token'] || '',
      target: url.searchParams.get('url') || '',
      referer: url.searchParams.get('referer') || ''
    });
    res.writeHead(200, { 'Content-Type': 'video/mp4' });
    res.end('DDL-BYTES');
  });

  const bridge = await startServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    if (url.pathname !== '/api/torrent/stream') return json(res, 404, { detail: 'not found' });
    bridgeCalls.push({
      token: req.headers['x-internal-token'] || '',
      magnet: url.searchParams.get('magnet') || ''
    });
    res.writeHead(200, { 'Content-Type': 'video/mp4' });
    res.end('TORRENT-BYTES');
  });

  const relay = new PlaybackRelay({
    secret: SECRET,
    resolverBaseUrl: resolver.url,
    resolverToken: SECRET,
    torrentBaseUrl: bridge.url,
    torrentToken: SECRET
  });

  const proxy = await startServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const target = relay.verify(
      url.searchParams.get('u') || '',
      url.searchParams.get('e') || '',
      url.searchParams.get('s') || ''
    );
    if (!target) return json(res, 403, { error: 'bad signature' });
    return relay.proxy(req, res, target);
  });

  try {
    const ddlUri = 'https://store1.gofile.io/download/abc/episode.mp4';
    const torrentUri = `${bridge.url}/api/torrent/stream?magnet=abc123`;
    const wrapped = relay.wrapOutcome({
      sources: [
        normalizeSource({
          uri: ddlUri,
          provider: 'AnimeTosho',
          sourceProviderId: 'animetosho:gofile',
          headers: { Referer: 'https://animetosho.org/' }
        }),
        normalizeSource({
          uri: torrentUri,
          provider: 'AnimeTosho',
          sourceProviderId: 'animetosho:torrent'
        })
      ]
    }, proxy.url);

    assert.equal(wrapped.sources.length, 2);
    assert.equal(wrapped.sources[0].relayed, true);
    assert.equal(wrapped.sources[1].relayed, true);
    assert.deepEqual(wrapped.sources[0].headers, { Referer: 'https://animetosho.org/' });
    assert.deepEqual(wrapped.sources[1].headers, {});

    const ddlRes = await fetch(wrapped.sources[0].uri, {
      headers: { Referer: 'https://animetosho.org/' }
    });
    assert.equal(ddlRes.status, 200);
    assert.equal(await ddlRes.text(), 'DDL-BYTES');
    assert.equal(resolverCalls.length, 1);
    assert.equal(resolverCalls[0].token, SECRET);
    assert.equal(resolverCalls[0].target, ddlUri);
    assert.equal(resolverCalls[0].referer, 'https://animetosho.org/');

    const torrentRes = await fetch(wrapped.sources[1].uri, {
      headers: { Range: 'bytes=0-10' }
    });
    assert.equal(torrentRes.status, 200);
    assert.equal(await torrentRes.text(), 'TORRENT-BYTES');
    assert.equal(bridgeCalls.length, 1);
    assert.equal(bridgeCalls[0].token, SECRET);
    assert.equal(bridgeCalls[0].magnet, 'abc123');
  } finally {
    proxy.server.close();
    resolver.server.close();
    bridge.server.close();
  }
});
