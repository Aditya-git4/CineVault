import test from 'node:test';
import assert from 'node:assert/strict';
import {
  normalizeTitle,
  extractYear,
  buildSearchTokens,
  similarity,
  findBestMatch,
  mergeRecords,
  computeCompleteness
} from '../engine/matcher.mjs';
import { parseAniListPage } from '../providers/anilist.mjs';
import { parseTmdbPage } from '../providers/tmdb.mjs';

test('Unicode title normalization and year extraction', () => {
  assert.equal(normalizeTitle('  Amélie: The Movie!  '), 'amelie the movie');
  assert.equal(normalizeTitle('Attack on Titan — Final'), 'attack on titan final');
  assert.equal(extractYear('2024-03-01'), 2024);
  assert.equal(extractYear('Released in 1999'), 1999);
  assert.equal(extractYear('unknown'), 0);
});

test('4-tier matching: exact provider ID, shared IMDb ID, exact normalized title+year, fuzzy duplicate without auto-merge', () => {
  const existing = [
    {
      id: 'tmdb_movie_693134',
      title: 'Dune: Part Two',
      normalizedTitle: 'dune part two',
      alternateTitles: ['Dune 2'],
      mediaType: 'MOVIE',
      releaseYear: 2024,
      tmdbId: '693134',
      imdbId: 'tt15239678',
      anilistId: '',
      movieboxId: ''
    }
  ];

  // Tier 1: Exact TMDB ID
  const t1 = findBestMatch({ title: 'Dune 2', mediaType: 'MOVIE', releaseYear: 2024, tmdbId: '693134' }, existing);
  assert.equal(t1.type, 'EXACT');
  assert.equal(t1.reason, 'TMDB_ID');

  // Tier 2: Shared IMDb ID
  const t2 = findBestMatch({ title: 'Dune Part 2', mediaType: 'MOVIE', releaseYear: 2024, imdbId: 'tt15239678' }, existing);
  assert.equal(t2.type, 'EXACT');
  assert.equal(t2.reason, 'IMDB_ID');

  // Tier 3: Exact normalized title + releaseYear
  const t3 = findBestMatch({ title: 'Dune — Part Two!', mediaType: 'MOVIE', releaseYear: 2024 }, existing);
  assert.equal(t3.type, 'EXACT');
  assert.equal(t3.reason, 'NORMALIZED_TITLE_YEAR');

  // Tier 4: Fuzzy similarity >= 0.82 -> FUZZY_DUPLICATE (never auto-merged)
  const t4 = findBestMatch({ title: 'Dune Part Twoo', mediaType: 'MOVIE', releaseYear: 2024 }, existing);
  assert.equal(t4.type, 'FUZZY_DUPLICATE');
  assert.ok(t4.similarityScore >= 0.82);

  // Completely different title -> NEW
  const t5 = findBestMatch({ title: 'Spirited Away', mediaType: 'ANIME', releaseYear: 2001 }, existing);
  assert.equal(t5.type, 'NEW');
});

test('Non-destructive merge preserves populated fields and respects provider priority', () => {
  const existing = mergeRecords(null, {
    title: 'Frieren: Beyond Journey\'s End',
    overview: 'An elf mage reflects on mortality after defeating the Demon King.',
    mediaType: 'ANIME',
    category: 'ANIME',
    releaseYear: 2023,
    originalLanguage: 'ja',
    genres: ['Adventure', 'Fantasy'],
    studios: ['Madhouse'],
    posterUrl: 'https://anilist.co/poster.jpg',
    backdropUrl: 'https://anilist.co/banner.jpg',
    anilistRating: 9.1,
    anilistId: '154587',
    primaryProvider: 'ANILIST'
  });

  // Merge secondary TMDB record with blank overview -> AniList fields must NOT be erased
  const merged = mergeRecords(existing, {
    title: 'Sousou no Frieren',
    overview: '',
    mediaType: 'ANIME',
    category: 'ANIME',
    releaseYear: 2023,
    genres: ['Drama'],
    tmdbRating: 8.9,
    tmdbId: '209867',
    imdbId: 'tt22248376',
    primaryProvider: 'TMDB'
  });

  assert.equal(merged.title, 'Frieren: Beyond Journey\'s End');
  assert.equal(merged.primaryProvider, 'ANILIST');
  assert.equal(merged.anilistId, '154587');
  assert.equal(merged.tmdbId, '209867');
  assert.equal(merged.imdbId, 'tt22248376');
  assert.ok(merged.genres.includes('Adventure') && merged.genres.includes('Drama'));
  assert.ok(Math.abs(merged.averageRating - 9.0) < 0.01);
  assert.ok(computeCompleteness(merged) >= 85);
});

test('AniList and TMDB page parsers normalize payloads cleanly', () => {
  const ani = parseAniListPage({
    data: {
      Page: {
        pageInfo: { currentPage: 1, lastPage: 5, hasNextPage: true },
        media: [{
          id: 21,
          title: { english: 'One Piece', romaji: 'ONE PIECE', native: 'ワンピース' },
          description: 'Gold Roger was known as the <b>Pirate King</b>.',
          seasonYear: 1999,
          genres: ['Action', 'Adventure'],
          averageScore: 88,
          popularity: 500000,
          countryOfOrigin: 'JP',
          coverImage: { extraLarge: 'https://img/op.jpg' },
          studios: { nodes: [{ name: 'Toei Animation' }] }
        }]
      }
    }
  }, 1);

  assert.equal(ani.items.length, 1);
  assert.equal(ani.hasNextPage, true);
  assert.equal(ani.items[0].anilistRating, 8.8);
  assert.equal(ani.items[0].overview, 'Gold Roger was known as the Pirate King.');

  const tmdb = parseTmdbPage({
    total_pages: 10,
    results: [{
      id: 19995,
      title: 'Avatar',
      original_title: 'Avatar',
      overview: 'On Pandora, a paraplegic Marine takes his brother\'s place.',
      release_date: '2009-12-18',
      original_language: 'en',
      genre_ids: [28, 878],
      vote_average: 7.6,
      popularity: 120.5,
      poster_path: '/avatar.jpg',
      backdrop_path: '/avatar_bg.jpg'
    }]
  }, 'MOVIES', false, 1);

  assert.equal(tmdb.items.length, 1);
  assert.equal(tmdb.hasNextPage, true);
  assert.equal(tmdb.items[0].tmdbId, '19995');
  assert.ok(tmdb.items[0].genres.includes('Sci-Fi'));
  assert.ok(buildSearchTokens({ title: 'Avatar', genres: ['Sci-Fi'], year: 2009 }).includes('avatar'));
  assert.ok(similarity('dune part two', 'dune part twoo') >= 0.82);
});
