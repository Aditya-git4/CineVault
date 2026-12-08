import test from 'node:test';
import assert from 'node:assert/strict';

import { SourceVerifier } from './sourceVerifier.mjs';

const TOKEN = 'test-internal-token-0123456789';
const HASH_A = 'a'.repeat(40);
const HASH_B = 'b'.repeat(40);
const HASH_C = 'c'.repeat(40);

function bridgeSource(hash, fileIdx = 0) {
  const magnet = encodeURIComponent(`magnet:?xt=urn:btih:${hash}`);
  return {
    provider: 'Torrentio',
    sourceProviderId: 'torrentio:torrent',
    uri: `http://bridge.local/api/torrent/stream?magnet=${magnet}&season=1&episode=2&fileIdx=${fileIdx}`,
    streamId: `torrentio:${hash}:${fileIdx}`,
    quality: '1080p'
  };
}

function jsonResponse(payload, status = 200) {
  return new Response(JSON.stringify(payload), {
    status,
    headers: { 'Content-Type': 'application/json' }
  });
}

test('verify puts playable torrents first and drops failed ones', async () => {
  const calls = [];
  const fetchImpl = async (url) => {
    calls.push(String(url));
    if (String(url).includes(HASH_A)) {
      return jsonResponse({ ok: true, peers: 12, latencyMs: 900 });
    }
    if (String(url).includes(HASH_B)) {
      return jsonResponse({ ok: false, reason: 'torrent has no peers', latencyMs: 5000 });
    }
    return jsonResponse({ ok: false, reason: 'unexpected' });
  };

  const verifier = new SourceVerifier({
    bridgeBaseUrl: 'http://bridge.local',
    bridgeToken: TOKEN,
    fetchImpl,
    minVerified: 1,
    concurrency: 2
  });

  const good = bridgeSource(HASH_A);
  const dead = bridgeSource(HASH_B);
  const ddl = {
    provider: 'MovieBox',
    sourceProviderId: 'moviebox:stream',
    uri: 'https://cdn.example/video.m3u8',
    quality: '1080p'
  };

  const result = await verifier.verify([dead, good, ddl], { season: 1, episode: 2 });

  assert.equal(result.length, 2);
  assert.equal(result[0].uri, good.uri);
  assert.equal(result[0].verified, true);
  assert.equal(result[1].uri, ddl.uri);
  assert.equal(result[1].verified, null);
  assert.ok(calls.some((url) => url.includes('/api/torrent/probe')));
});

test('verify keeps an overloaded-bridge source as unknown instead of dead', async () => {
  const fetchImpl = async (url) => {
    if (String(url).includes(HASH_A)) {
      return jsonResponse({ ok: true, peers: 5, speedBps: 1_500_000, latencyMs: 700 });
    }
    return jsonResponse({ ok: false, reason: 'bridge at capacity', latencyMs: 5 });
  };
  const verifier = new SourceVerifier({
    bridgeBaseUrl: 'http://bridge.local',
    bridgeToken: TOKEN,
    fetchImpl,
    minVerified: 1,
    concurrency: 2
  });

  const good = bridgeSource(HASH_A);
  const overloaded = bridgeSource(HASH_B);
  const result = await verifier.verify([overloaded, good], { season: 1, episode: 2 });

  assert.equal(result.length, 2);
  assert.equal(result[0].uri, good.uri);
  assert.equal(result[0].verified, true);
  assert.equal(result[1].uri, overloaded.uri);
  assert.equal(result[1].verified, null);
});

test('verify keeps the original order when every probe fails', async () => {
  const fetchImpl = async () => jsonResponse({ ok: false, reason: 'bridge down' });
  const verifier = new SourceVerifier({
    bridgeBaseUrl: 'http://bridge.local',
    bridgeToken: TOKEN,
    fetchImpl,
    minVerified: 3,
    concurrency: 4
  });

  const first = bridgeSource(HASH_A);
  const second = bridgeSource(HASH_B);
  const result = await verifier.verify([first, second], { season: 1, episode: 1 });

  assert.deepEqual(result.map((source) => source.uri), [first.uri, second.uri]);
});

test('verify caches successful probes', async () => {
  let calls = 0;
  const fetchImpl = async () => {
    calls += 1;
    return jsonResponse({ ok: true, peers: 5, latencyMs: 400 });
  };
  const verifier = new SourceVerifier({
    bridgeBaseUrl: 'http://bridge.local',
    bridgeToken: TOKEN,
    fetchImpl,
    minVerified: 1
  });

  const source = bridgeSource(HASH_C);
  await verifier.verify([source], { season: 1, episode: 1 });
  await verifier.verify([source], { season: 1, episode: 1 });

  assert.equal(calls, 1);
});

test('verify stops probing at the deadline and keeps unprobed sources', async () => {
  let calls = 0;
  const fetchImpl = (url, options) => {
    calls += 1;
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => resolve(jsonResponse({ ok: true, peers: 3 })), 5_000);
      options.signal?.addEventListener('abort', () => {
        clearTimeout(timer);
        const err = new Error('aborted');
        err.name = 'AbortError';
        reject(err);
      }, { once: true });
    });
  };
  const verifier = new SourceVerifier({
    bridgeBaseUrl: 'http://bridge.local',
    bridgeToken: TOKEN,
    fetchImpl,
    deadlineMs: 1_000,
    concurrency: 2,
    minVerified: 3,
    maxProbe: 6
  });

  const sources = [
    bridgeSource(HASH_A),
    bridgeSource(HASH_B),
    bridgeSource(HASH_C),
    bridgeSource('d'.repeat(40))
  ];
  const started = Date.now();
  const result = await verifier.verify(sources, { season: 1, episode: 1 });
  const elapsed = Date.now() - started;

  assert.ok(elapsed < 3_000, `verify took ${elapsed}ms`);
  // Only the first batch was attempted; the rest never reached the bridge.
  assert.equal(calls, 2);
  // Nothing verified, so the provider's original list is preserved.
  assert.deepEqual(result.map((source) => source.uri), sources.map((source) => source.uri));
});

test('verify ranks metadata-alive sources above dead ones', async () => {
  const fetchImpl = async (url) => {
    if (String(url).includes(HASH_A)) {
      return jsonResponse({ ok: false, alive: true, reason: 'torrent data timed out', peers: 0, latencyMs: 6000 });
    }
    return jsonResponse({ ok: false, reason: 'torrent has no peers', latencyMs: 8000 });
  };
  const verifier = new SourceVerifier({
    bridgeBaseUrl: 'http://bridge.local',
    bridgeToken: TOKEN,
    fetchImpl,
    minVerified: 3,
    concurrency: 4
  });

  const alive = bridgeSource(HASH_A);
  const dead = bridgeSource(HASH_B);
  const result = await verifier.verify([dead, alive], { season: 1, episode: 1 });

  assert.equal(result.length, 1);
  assert.equal(result[0].uri, alive.uri);
  assert.equal(result[0].verified, null);
  assert.equal(result[0].alive, true);
});

test('verify ranks a fast swarm above a trickling one', async () => {
  const fetchImpl = async (url) => {
    if (String(url).includes(HASH_A)) {
      return jsonResponse({ ok: true, peers: 2, speedBps: 80_000, latencyMs: 900 });
    }
    return jsonResponse({ ok: true, peers: 9, speedBps: 2_000_000, latencyMs: 500 });
  };
  const verifier = new SourceVerifier({
    bridgeBaseUrl: 'http://bridge.local',
    bridgeToken: TOKEN,
    fetchImpl,
    minVerified: 2,
    concurrency: 2
  });

  const slow = bridgeSource(HASH_A);
  const fast = bridgeSource(HASH_B);
  const result = await verifier.verify([slow, fast], { season: 1, episode: 1 });

  assert.equal(result[0].uri, fast.uri);
  assert.equal(result[0].probeSpeedBps, 2_000_000);
  assert.equal(result[1].probeSpeedBps, 80_000);
});

test('verify is a no-op when the bridge token is missing', async () => {
  const verifier = new SourceVerifier({
    bridgeBaseUrl: 'http://bridge.local',
    bridgeToken: 'short',
    fetchImpl: async () => jsonResponse({ ok: true })
  });
  const sources = [bridgeSource(HASH_A)];
  const result = await verifier.verify(sources, { season: 1, episode: 1 });
  assert.equal(result, sources);
});
