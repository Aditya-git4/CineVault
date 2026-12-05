import test from 'node:test';
import assert from 'node:assert/strict';

import { detectStreamFormat, normalizeSource } from './types.mjs';

test('detectStreamFormat prefers the container hint over the codec hint', () => {
  assert.equal(detectStreamFormat('http://bridge/stream?magnet=x', 'mkv', 'video/x-matroska').format, 'MKV');
  assert.equal(detectStreamFormat('http://bridge/stream?magnet=x', 'mp4', 'video/mp4').format, 'MP4');
  // An MKV file whose codec is H.264 must not be mislabelled MP4.
  assert.equal(detectStreamFormat('http://bridge/stream', 'mkv', 'h264').format, 'MKV');
  assert.equal(detectStreamFormat('http://bridge/stream', 'webm', 'vp9').format, 'WEBM');
});

test('detectStreamFormat keeps HLS/DASH detection intact', () => {
  assert.equal(detectStreamFormat('https://cdn.example/master.m3u8').format, 'HLS');
  assert.equal(detectStreamFormat('https://cdn.example/manifest.mpd').format, 'DASH');
  assert.equal(detectStreamFormat('https://cdn.example/video', '', 'application/x-mpegURL').format, 'HLS');
});

test('detectStreamFormat only marks real containers as unsupported', () => {
  assert.equal(detectStreamFormat('https://cdn.example/clip.flv').supported, false);
  assert.equal(detectStreamFormat('magnet:?xt=urn:btih:abc').supported, false);
  // A codec-only hint is still playable; ExoPlayer sniffs the container.
  assert.equal(detectStreamFormat('http://bridge/stream', 'hevc').supported, true);
});

test('normalizeSource preserves the probe verdict', () => {
  const verified = normalizeSource({ uri: 'http://bridge/stream?magnet=x', provider: 'Torrentio', verified: true });
  assert.equal(verified.verified, true);
  const dead = normalizeSource({ uri: 'http://bridge/stream?magnet=x', provider: 'Torrentio', verified: false });
  assert.equal(dead.verified, false);
  const unprobed = normalizeSource({ uri: 'http://bridge/stream?magnet=x', provider: 'Torrentio' });
  assert.equal(unprobed.verified, null);
});
