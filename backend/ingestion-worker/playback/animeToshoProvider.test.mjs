import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';

import { parseRssItem, parseRssFeed } from './animetosho/rssClient.mjs';
import { parseEpisode, parseReleaseTitle, rankReleases } from './animetosho/releaseMatcher.mjs';
import { AnimeToshoProvider } from './providers/animeToshoProvider.mjs';
import { PLAYBACK_STATUS } from './types.mjs';

const TOKEN = 'animetosho-test-internal-token-1';

function startServer(handler) {
  return new Promise((resolve) => {
    const server = http.createServer(handler);
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, url: `http://127.0.0.1:${addr.port}` });
    });
  });
}

function closeServer(instance) {
  return new Promise((resolve) => instance.server.close(resolve));
}

function json(res, status, payload) {
  res.writeHead(status, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify(payload));
}

function rssItem({ title, gofile = '', magnet = '', size = '1.4 GiB' }) {
  const anchors = [
    '<a href="https://animetosho.org/download/torrent/1.torrent">Torrent</a>',
    magnet ? `<a href="${magnet}">Magnet</a>` : '',
    gofile ? `<a href="${gofile}">GoFile</a>` : ''
  ].filter(Boolean).join(' | ');
  return `<item>
    <title>${title}</title>
    <link>https://animetosho.org/view/1</link>
    <guid>animetosho-1</guid>
    <pubDate>Mon, 01 Dec 2025 10:00:00 +0000</pubDate>
    <description><![CDATA[Total Size: ${size}<br/>Download Links: ${anchors}]]></description>
  </item>`;
}

function rssFeed(items = []) {
  return `<?xml version="1.0" encoding="UTF-8"?>
  <rss version="2.0"><channel><title>AnimeTosho</title>${items.join('')}</channel></rss>`;
}

test('parseRssItem extracts size, magnet and DDL host links', () => {
  const item = parseRssItem(rssItem({
    title: 'Sousou no Frieren S01E05 1080p',
    gofile: 'https://gofile.io/d/ABC123',
    magnet: 'magnet:?xt=urn:btih:deadbeef',
    size: '1.4 GiB'
  }).replace(/^<item>/, '').replace(/<\/item>$/, ''));

  assert.equal(item.title, 'Sousou no Frieren S01E05 1080p');
  assert.equal(item.sizeBytes, Math.round(1.4 * 1024 ** 3));
  assert.equal(item.magnet, 'magnet:?xt=urn:btih:deadbeef');
  assert.equal(item.ddl.gofile.url, 'https://gofile.io/d/ABC123');
  assert.deepEqual(item.ddlHosts, ['gofile']);
  assert.match(item.torrentUrl, /\.torrent$/);
});

test('parseRssFeed parses multiple items', () => {
  const feed = rssFeed([
    rssItem({ title: 'Show S01E01 1080p', gofile: 'https://gofile.io/d/A' }),
    rssItem({ title: 'Show S01E02 1080p', gofile: 'https://gofile.io/d/B' })
  ]);
  const items = parseRssFeed(feed);
  assert.equal(items.length, 2);
  assert.equal(items[1].ddl.gofile.url, 'https://gofile.io/d/B');
});

test('parseReleaseTitle detects dub, season, episode and quality', () => {
  const parsed = parseReleaseTitle('[Yameii] Frieren - S02E10 [English Dub] [1080p H264]');
  assert.equal(parsed.season, 2);
  assert.equal(parsed.episode, 10);
  assert.equal(parsed.audioKind, 'dub');
  assert.equal(parsed.quality, '1080p');
  assert.equal(parsed.codec, 'H.264');
});

test('parseReleaseTitle treats dual audio as multi and detects batches', () => {
  const multi = parseReleaseTitle('[Group] Show S01E03 Dual Audio 720p');
  assert.equal(multi.audioKind, 'multi');
  const batch = parseReleaseTitle('[SubsPlease] Show S2 (01-10) (1080p) [Batch]');
  assert.equal(batch.isBatch, true);
  assert.equal(batch.season, 2);
});

test('parseEpisode records the span of a bare batch range', () => {
  const bare = parseEpisode('[Raze] Overgeared - 01-10 (Dual-Audio) (Multi-Sub) x265 10bit 1080p');
  assert.equal(bare.episode, 1);
  assert.equal(bare.episodeStart, 1);
  assert.equal(bare.episodeEnd, 10);
  assert.equal(bare.isBatch, true);

  // A single episode must not be mistaken for a range.
  const single = parseEpisode('[SubsPlease] Sousou no Frieren - 05 (1080p)');
  assert.equal(single.episode, 5);
  assert.equal(single.isBatch, false);

  // Year spans and resolutions are not episode ranges.
  const year = parseEpisode('Show 2020-2024 1080p');
  assert.equal(year.isBatch, false);
});

test('rankReleases accepts an absolute-numbered release across seasons', () => {
  const release = {
    title: 'One Piece S01E1162 A Gargantuan Wave of Emotion 1080p',
    ddlHosts: ['gofile'],
    magnet: 'magnet:?x',
    parsed: parseReleaseTitle('One Piece S01E1162 A Gargantuan Wave of Emotion 1080p')
  };
  // Without the absolute hint the season label (1) does not match S23.
  assert.deepEqual(rankReleases([release], { title: 'One Piece', season: 23, episode: 1162 }), []);
  // With it, the absolute episode wins even though the season label differs.
  const ranked = rankReleases([release], {
    title: 'One Piece', season: 23, episode: 1162, absoluteEpisode: 1162
  });
  assert.equal(ranked.length, 1);
});

test('parseEpisode records the span of a batch range', () => {
  const se = parseEpisode('[ToonsHub] BLEACH Thousand-Year Blood War S01E41-E50 1080p [Batch]');
  assert.equal(se.season, 1);
  assert.equal(se.episodeStart, 41);
  assert.equal(se.episodeEnd, 50);
  assert.equal(se.isBatch, true);

  const bracket = parseEpisode('[SubsPlease] Sousou no Frieren S2 (01-10) (1080p) [Batch]');
  assert.equal(bracket.season, 2);
  assert.equal(bracket.episodeStart, 1);
  assert.equal(bracket.episodeEnd, 10);
  assert.equal(bracket.isBatch, true);
});

test('rankReleases rejects a batch whose range excludes the episode', () => {
  const batch = {
    title: '[ToonsHub] BLEACH Thousand-Year Blood War S01E41-E50 1080p [Batch]',
    ddlHosts: ['gofile'],
    magnet: 'magnet:?x',
    parsed: parseReleaseTitle('[ToonsHub] BLEACH Thousand-Year Blood War S01E41-E50 1080p [Batch]')
  };
  const request = { title: 'BLEACH Thousand-Year Blood War', season: 1, episode: 1, audioPreference: 'sub' };
  assert.deepEqual(rankReleases([batch], request), []);

  const inside = rankReleases([batch], { ...request, episode: 45 });
  assert.equal(inside.length, 1);
  assert.equal(inside[0].release, batch);
});

test('rankReleases accepts a bracket batch that contains the episode', () => {
  const batch = {
    title: '[SubsPlease] Sousou no Frieren S1 (01-10) (1080p) [Batch]',
    ddlHosts: ['gofile'],
    parsed: parseReleaseTitle('[SubsPlease] Sousou no Frieren S1 (01-10) (1080p) [Batch]')
  };
  const ranked = rankReleases([batch], { title: 'Sousou no Frieren', season: 1, episode: 5 });
  assert.equal(ranked.length, 1);
});

test('rankReleases prefers English dub when dub is requested', () => {
  const sub = { title: 'Show S01E05 1080p', ddlHosts: ['gofile'], magnet: 'magnet:?x', parsed: parseReleaseTitle('Show S01E05 1080p') };
  const dub = { title: 'Show S01E05 English Dub 1080p', ddlHosts: ['gofile'], magnet: 'magnet:?x', parsed: parseReleaseTitle('Show S01E05 English Dub 1080p') };
  const ranked = rankReleases([sub, dub], { title: 'Show', season: 1, episode: 5, audioPreference: 'dub' });
  assert.equal(ranked[0].release, dub);
  assert.equal(ranked[0].parsed.audioKind, 'dub');
});

test('rankReleases matches an alternate (native) title', () => {
  const release = {
    title: 'Sousou no Frieren S01E05 1080p',
    ddlHosts: ['gofile'],
    magnet: 'magnet:?x',
    parsed: parseReleaseTitle('Sousou no Frieren S01E05 1080p')
  };
  const ranked = rankReleases([release], {
    title: 'Frieren: Beyond Journey\'s End',
    titles: ['Frieren: Beyond Journey\'s End', 'Sousou no Frieren'],
    season: 1,
    episode: 5,
    audioPreference: 'sub'
  });
  assert.equal(ranked.length, 1);
  assert.equal(ranked[0].release, release);
});

test('AnimeToshoProvider stays disabled by default', () => {
  const provider = new AnimeToshoProvider({});
  assert.equal(provider.enabled, false);
  assert.equal(provider.isConfigured, false);
});

test('AnimeToshoProvider health check sends the internal token', async () => {
  let seenToken = null;
  const mock = await startServer((req, res) => {
    const url = new URL(req.url, 'http://localhost');
    if (url.pathname === '/api/animetosho/health') {
      seenToken = req.headers['x-internal-token'] || null;
      if (seenToken !== TOKEN) return json(res, 401, { error: 'invalid internal token' });
      return json(res, 200, { status: 'healthy', ready: true, browser: true });
    }
    return json(res, 404, { error: 'not found' });
  });

  try {
    const provider = new AnimeToshoProvider({
      feedBaseUrl: mock.url,
      resolverBaseUrl: mock.url,
      resolverToken: TOKEN,
      enabled: true,
      timeoutMs: 5000
    });
    const health = await provider.checkHealth();
    assert.equal(seenToken, TOKEN);
    assert.equal(health.healthy, true);
    assert.equal(health.browser, true);
  } finally {
    await closeServer(mock);
  }
});

test('AnimeToshoProvider resolves a DDL mirror through the resolver sidecar', async () => {
  const calls = { feed: 0, resolve: 0 };
  const mock = await startServer((req, res) => {
    const url = new URL(req.url, 'http://localhost');
    if (url.pathname === '/rss2') {
      calls.feed += 1;
      res.writeHead(200, { 'Content-Type': 'application/rss+xml' });
      return res.end(rssFeed([
        rssItem({
          title: '[Yameii] Frieren - S01E05 [English Dub] [1080p H264]',
          gofile: 'https://gofile.io/d/ABC123'
        })
      ]));
    }
    if (url.pathname === '/api/animetosho/resolve' && req.method === 'POST') {
      calls.resolve += 1;
      assert.equal(req.headers['x-internal-token'], TOKEN);
      return json(res, 200, {
        directUrl: 'https://store1.gofile.io/download/abc/episode05.mp4',
        mimeType: 'video/mp4',
        sizeBytes: 500000000
      });
    }
    return json(res, 404, { error: 'not found' });
  });

  try {
    const provider = new AnimeToshoProvider({
      feedBaseUrl: mock.url,
      resolverBaseUrl: mock.url,
      resolverToken: TOKEN,
      enabled: true,
      timeoutMs: 5000
    });

    const match = await provider.matchMedia({ title: 'Frieren', mediaType: 'ANIME', releaseYear: '2023' });
    assert.ok(match?.externalId?.startsWith('animetosho:'));

    const outcome = await provider.resolveSources({
      externalId: match.externalId,
      season: 1,
      episode: 5,
      audioPreference: 'dub'
    });

    assert.equal(outcome.status, PLAYBACK_STATUS.AVAILABLE);
    assert.equal(outcome.sources.length, 1);
    assert.equal(outcome.sources[0].format, 'MP4');
    assert.equal(outcome.sources[0].audioKind, 'dub');
    assert.equal(outcome.activeLanguageId, 'dub');
    assert.ok(outcome.languages.some((l) => l.id === 'dub'));
    assert.ok(calls.feed >= 1);
    assert.equal(calls.resolve, 1);
  } finally {
    await closeServer(mock);
  }
});

test('AnimeToshoProvider falls back to torrent bridge when no DDL resolves', async () => {
  const mock = await startServer((req, res) => {
    const url = new URL(req.url, 'http://localhost');
    if (url.pathname === '/rss2') {
      res.writeHead(200, { 'Content-Type': 'application/rss+xml' });
      return res.end(rssFeed([
        rssItem({
          title: '[SubsPlease] Frieren S01E05 (1080p)',
          magnet: 'magnet:?xt=urn:btih:abc123'
        })
      ]));
    }
    if (url.pathname === '/api/animetosho/resolve') {
      return json(res, 502, { error: 'all hosts failed' });
    }
    return json(res, 404, { error: 'not found' });
  });

  try {
    const provider = new AnimeToshoProvider({
      feedBaseUrl: mock.url,
      resolverBaseUrl: mock.url,
      resolverToken: TOKEN,
      torrentBridgeBaseUrl: 'http://cinevault-torrent-bridge:8098',
      torrentBridgeToken: TOKEN,
      enabled: true,
      timeoutMs: 5000
    });

    const match = await provider.matchMedia({ title: 'Frieren', mediaType: 'ANIME' });
    const outcome = await provider.resolveSources({
      externalId: match.externalId,
      season: 1,
      episode: 5,
      audioPreference: 'sub'
    });

    assert.equal(outcome.status, PLAYBACK_STATUS.AVAILABLE);
    assert.equal(outcome.sources.length, 1);
    assert.equal(outcome.sources[0].sourceProviderId, 'animetosho:torrent');
    assert.match(outcome.sources[0].uri, /\/api\/torrent\/stream\?magnet=/);
    assert.equal(outcome.sources[0].audioKind, 'sub');
  } finally {
    await closeServer(mock);
  }
});

test('AnimeToshoProvider starts the torrent fallback when DDL is slow', async () => {
  const mock = await startServer((req, res) => {
    const url = new URL(req.url, 'http://localhost');
    if (url.pathname === '/rss2') {
      res.writeHead(200, { 'Content-Type': 'application/rss+xml' });
      return res.end(rssFeed([
        rssItem({
          title: '[SubsPlease] Frieren S01E05 (1080p)',
          magnet: 'magnet:?xt=urn:btih:slowddl',
          gofile: 'https://gofile.io/d/SLOW'
        })
      ]));
    }
    // Never answer: simulates a mirror that stalls past the race window.
    if (url.pathname === '/api/animetosho/resolve') return;
    return json(res, 404, { error: 'not found' });
  });

  try {
    const provider = new AnimeToshoProvider({
      feedBaseUrl: mock.url,
      resolverBaseUrl: mock.url,
      resolverToken: TOKEN,
      torrentBridgeBaseUrl: 'http://cinevault-torrent-bridge:8098',
      torrentBridgeToken: TOKEN,
      enabled: true,
      timeoutMs: 20000,
      ddlRaceMs: 2000
    });

    const match = await provider.matchMedia({ title: 'Frieren', mediaType: 'ANIME' });
    const started = Date.now();
    const outcome = await provider.resolveSources({
      externalId: match.externalId,
      season: 1,
      episode: 5,
      audioPreference: 'sub'
    });
    const elapsed = Date.now() - started;

    assert.equal(outcome.status, PLAYBACK_STATUS.AVAILABLE);
    assert.equal(outcome.sources.length, 1);
    assert.equal(outcome.sources[0].sourceProviderId, 'animetosho:torrent');
    // The stalled DDL request must not delay playback to its full timeout.
    assert.ok(elapsed < 10000, `expected torrent fallback under 10s, took ${elapsed}ms`);
  } finally {
    await closeServer(mock);
  }
});

test('AnimeToshoProvider reports NO_STREAM_FOUND when nothing matches the episode', async () => {
  const mock = await startServer((req, res) => {
    const url = new URL(req.url, 'http://localhost');
    if (url.pathname === '/rss2') {
      res.writeHead(200, { 'Content-Type': 'application/rss+xml' });
      return res.end(rssFeed([
        rssItem({ title: 'Other Show S01E01 1080p', gofile: 'https://gofile.io/d/X' })
      ]));
    }
    return json(res, 404, { error: 'not found' });
  });

  try {
    const provider = new AnimeToshoProvider({
      feedBaseUrl: mock.url,
      resolverBaseUrl: mock.url,
      resolverToken: TOKEN,
      enabled: true,
      timeoutMs: 5000
    });
    const match = await provider.matchMedia({ title: 'Frieren', mediaType: 'ANIME' });
    const outcome = await provider.resolveSources({
      externalId: match.externalId,
      season: 1,
      episode: 5,
      audioPreference: 'sub'
    });
    assert.equal(outcome.status, PLAYBACK_STATUS.NO_STREAM_FOUND);
    assert.equal(outcome.sources.length, 0);
  } finally {
    await closeServer(mock);
  }
});
