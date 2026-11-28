import test from 'node:test';
import assert from 'node:assert/strict';
import {
  sanitizeMovieBoxId,
  isUnreleased,
  selectUnambiguousMatch,
  MovieBoxCloudPlaybackService
} from './movieboxPlayback.mjs';

test('sanitizeMovieBoxId rejects TMDB/AniList IDs and preserves raw MovieBox IDs', () => {
  assert.equal(sanitizeMovieBoxId('tmdb_movie_550'), '');
  assert.equal(sanitizeMovieBoxId('anilist_anime_21'), '');
  assert.equal(sanitizeMovieBoxId('moviebox_movie_77123'), '77123');
  assert.equal(sanitizeMovieBoxId('mb-9921'), 'mb-9921');
});

test('isUnreleased accurately detects future release dates and statuses', () => {
  assert.equal(isUnreleased({ releaseDate: '2099-05-01', todayIso: '2026-11-28' }), true);
  assert.equal(isUnreleased({ status: 'UPCOMING', todayIso: '2026-11-28' }), true);
  assert.equal(isUnreleased({ releaseDate: '2019-04-26', status: 'Released', todayIso: '2026-11-28' }), false);
});

test('selectUnambiguousMatch chooses exact title + year + type and rejects mismatches', () => {
  const match = selectUnambiguousMatch(
    { title: 'Spirited Away', originalTitle: 'Sen to Chihiro', releaseYear: '2001', mediaType: 'ANIME' },
    [
      { subjectId: 'mb_wrong', title: 'Spirited Away', releaseYear: '2020', mediaType: 'MOVIE' },
      { subjectId: 'mb_right', title: 'Spirited Away', releaseYear: '2001', mediaType: 'ANIME' }
    ]
  );
  assert.ok(match);
  assert.equal(match.rawId, 'mb_right');
});

test('MovieBoxCloudPlaybackService checks availability and resolves fresh streams', async () => {
  const mockFetch = async (url) => {
    if (url.includes('/search')) {
      return {
        status: 200,
        ok: true,
        text: async () => JSON.stringify({
          items: [{ subjectId: 'mb_101', title: 'The Matrix', releaseYear: '1999', subjectType: 1 }]
        })
      };
    }
    if (url.includes('/play-info-v2/mb_101')) {
      return {
        status: 200,
        ok: true,
        text: async () => JSON.stringify({
          streams: [{ url: 'https://cdn.example.com/matrix.m3u8', quality: '1080p', format: 'HLS' }]
        })
      };
    }
    if (url.includes('/subtitles/mb_101')) {
      return {
        status: 200,
        ok: true,
        text: async () => JSON.stringify({
          captions: [{ id: 'en', lan: 'en', lanName: 'English', url: 'https://cdn.example.com/matrix.vtt' }]
        })
      };
    }
    return { status: 404, ok: false, text: async () => '{}' };
  };

  const svc = new MovieBoxCloudPlaybackService({
    movieboxBaseUrl: 'https://mock-moviebox.local',
    fetchImpl: mockFetch
  });

  const avail = await svc.checkAvailability({
    mediaId: 'tmdb_movie_603',
    title: 'The Matrix',
    releaseYear: '1999',
    releaseDate: '1999-03-31',
    mediaType: 'MOVIE'
  });

  assert.equal(avail.state, 'AVAILABLE');
  assert.equal(avail.movieboxSubjectId, 'mb_101');
  assert.equal(avail.streams.length, 1);
  assert.equal(avail.subtitles.length, 1);
});
