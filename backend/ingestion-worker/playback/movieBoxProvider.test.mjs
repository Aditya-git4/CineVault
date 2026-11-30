import test from 'node:test';
import assert from 'node:assert/strict';

import { MovieBoxProvider, isAntiPiracyPlaceholder } from './providers/movieBoxProvider.mjs';
import { PLAYBACK_STATUS } from './types.mjs';

const TRAP = 'https://macdn.aoneroom.com/other/2026/10/10/80da52722ee7de7a4303290af6783424.mp4';

test('isAntiPiracyPlaceholder flags MovieBox trap clips only', () => {
  assert.equal(isAntiPiracyPlaceholder(TRAP), true);
  assert.equal(isAntiPiracyPlaceholder('https://cdn.example/notice.mp4'), true);
  assert.equal(isAntiPiracyPlaceholder('https://macdn.aoneroom.com/real/movie.mp4'), false);
  assert.equal(isAntiPiracyPlaceholder('https://cdn.example/movie.m3u8'), false);
  assert.equal(isAntiPiracyPlaceholder(''), false);
});

test('MovieBox provider never exposes the anti-piracy placeholder as a stream', async () => {
  const fetchImpl = async (url) => {
    if (url.includes('/stream/')) {
      return {
        status: 200,
        ok: true,
        text: async () => JSON.stringify({
          url: TRAP,
          cookie: 'token',
          duration: 23,
          subtitles: [],
          isHls: false,
          streamId: '3017343561827342496',
          qualityList: ['360p', '480p', '1080p']
        })
      };
    }
    return { status: 404, ok: false, text: async () => '{}' };
  };

  const provider = new MovieBoxProvider({
    baseUrl: 'https://moviebox.example',
    timeoutMs: 2000,
    fetchImpl
  });

  const result = await provider.resolveSources({ externalId: '6391474290696802080' });
  assert.equal(result.status, PLAYBACK_STATUS.NO_STREAM_FOUND);
  assert.equal(result.sources.length, 0);
  assert.match(result.message, /anti-piracy placeholder/i);
});
