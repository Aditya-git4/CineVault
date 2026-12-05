import test from 'node:test';
import assert from 'node:assert/strict';

import {
  parseReleaseTitle,
  rankReleases,
  scoreRelease
} from './animetosho/releaseMatcher.mjs';
import { seasonFromTitles } from './providers/nyaaProvider.mjs';

const JUDAS_BATCH = '[Judas] Black Clover (Seasons 1-4 + Extras) [BD 1080p][HEVC x265 10bit][Dual-Audio][Multi-Subs] (Batch)';
const SEASON_TWO_EPISODE = 'Black Clover 2nd Season - 01 [1080p CR WEB-DL AAC H.264]';
const OLD_SERIES_EPISODE = 'Black Clover (2017) S02E01 1080p WEB-DL x264';

test('parseReleaseTitle marks a multi-season batch and extracts its year', () => {
  const parsed = parseReleaseTitle(JUDAS_BATCH);
  assert.equal(parsed.isBatch, true);
  assert.equal(parsed.isMultiSeason, true);
  assert.equal(parsed.seasonStart, 1);
  assert.equal(parsed.seasonEnd, 4);

  const old = parseReleaseTitle(OLD_SERIES_EPISODE);
  assert.equal(old.releaseYear, 2017);
  assert.equal(old.isMultiSeason, false);
});

test('rankReleases rejects a multi-season batch for a specific new season', () => {
  const ranked = rankReleases(
    [{ title: JUDAS_BATCH, magnet: 'magnet:?xt=urn:btih:' + 'a'.repeat(40) }],
    {
      title: 'Black Clover Season 2',
      titles: ['Black Clover Season 2', 'Black Clover 2nd Season'],
      season: 2,
      episode: 1,
      releaseYear: 2026,
      audioPreference: 'sub'
    }
  );
  assert.equal(ranked.length, 0);
});

test('rankReleases rejects a release from a different year', () => {
  const ranked = rankReleases(
    [{ title: OLD_SERIES_EPISODE, magnet: 'magnet:?xt=urn:btih:' + 'b'.repeat(40) }],
    {
      title: 'Black Clover Season 2',
      titles: ['Black Clover Season 2'],
      season: 2,
      episode: 1,
      releaseYear: 2026,
      audioPreference: 'sub'
    }
  );
  assert.equal(ranked.length, 0);
});

test('rankReleases accepts the 2nd Season single episode and prefers it over a batch', () => {
  const releases = [
    { title: JUDAS_BATCH, magnet: 'magnet:?xt=urn:btih:' + 'c'.repeat(40) },
    { title: SEASON_TWO_EPISODE, magnet: 'magnet:?xt=urn:btih:' + 'd'.repeat(40) }
  ];
  const ranked = rankReleases(releases, {
    title: 'Black Clover Season 2',
    titles: ['Black Clover Season 2', 'Black Clover 2nd Season'],
    season: 2,
    episode: 1,
    releaseYear: 2026,
    audioPreference: 'sub'
  });
  assert.equal(ranked.length, 1);
  assert.equal(ranked[0].release.title, SEASON_TWO_EPISODE);
});

test('scoreRelease still accepts a same-season batch that contains the episode', () => {
  const result = scoreRelease(
    { title: 'Black Clover S02 (01-12) 1080p', magnet: 'magnet:?xt=urn:btih:' + 'e'.repeat(40) },
    {
      title: 'Black Clover Season 2',
      titles: ['Black Clover Season 2'],
      season: 2,
      episode: 1,
      releaseYear: 2026,
      audioPreference: 'sub'
    }
  );
  assert.ok(result);
});

test('seasonFromTitles recovers the franchise season from sequel titles', () => {
  assert.equal(seasonFromTitles(['Black Clover Season 2', 'Black Clover 2nd Season']), 2);
  assert.equal(seasonFromTitles(['Black Clover 2nd Season']), 2);
  assert.equal(seasonFromTitles(['Frieren: Beyond Journey’s End']), 0);
  assert.equal(seasonFromTitles(['Attack on Titan Final Season']), 0);
});
