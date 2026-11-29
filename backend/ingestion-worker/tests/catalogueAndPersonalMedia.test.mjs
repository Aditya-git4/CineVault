import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';

import { createCineVaultBackend } from '../server.mjs';
import { validateUserMediaUrl, sanitizePersonalHeaders } from '../playback/personalMediaService.mjs';
import { JellyfinProvider } from '../playback/providers/jellyfinProvider.mjs';
import { PLAYBACK_STATUS } from '../playback/types.mjs';

function startServer(handler) {
  return new Promise((resolve) => {
    const server = http.createServer(handler);
    server.listen(0, '127.0.0.1', () => {
      const addr = server.address();
      resolve({ server, url: `http://127.0.0.1:${addr.port}` });
    });
  });
}

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' }
  });
}

function createMockUpstreamFetch() {
  const calls = [];
  const fetchImpl = async (input, init = {}) => {
    const urlStr = typeof input === 'string' ? input : input.url;
    calls.push({ url: urlStr, method: init.method || 'GET', body: init.body || null });

    // TMDB Movie & TV endpoints
    if (urlStr.startsWith('https://api.themoviedb.org/3/')) {
      const parsed = new URL(urlStr);
      const path = parsed.pathname.replace('/3', '');

      if (path === '/trending/movie/week' || path === '/movie/popular' || path === '/movie/now_playing' || path === '/movie/top_rated' || path === '/movie/upcoming' || path === '/discover/movie' || path === '/search/movie') {
        return jsonResponse({
          page: 1,
          total_pages: 3,
          results: [
            {
              id: 27205,
              title: 'Inception',
              original_title: 'Inception',
              overview: 'A thief who steals corporate secrets through dream-sharing technology.',
              poster_path: '/inception_poster.jpg',
              backdrop_path: '/inception_backdrop.jpg',
              release_date: '2010-07-16',
              vote_average: 8.4,
              popularity: 185.2,
              genre_ids: [28, 878, 53],
              original_language: 'en'
            }
          ]
        });
      }

      if (path === '/movie/27205') {
        return jsonResponse({
          id: 27205,
          title: 'Inception',
          original_title: 'Inception',
          overview: 'A thief who steals corporate secrets through dream-sharing technology.',
          poster_path: '/inception_poster.jpg',
          backdrop_path: '/inception_backdrop.jpg',
          release_date: '2010-07-16',
          runtime: 148,
          vote_average: 8.4,
          popularity: 185.2,
          status: 'Released',
          original_language: 'en',
          genres: [{ id: 28, name: 'Action' }, { id: 878, name: 'Sci-Fi' }],
          production_companies: [{ name: 'Syncopy' }],
          external_ids: { imdb_id: 'tt1375666' },
          credits: {
            cast: [{ name: 'Leonardo DiCaprio', character: 'Dom Cobb', profile_path: '/leo.jpg' }],
            crew: [{ name: 'Christopher Nolan', job: 'Director', profile_path: '/nolan.jpg' }]
          },
          videos: {
            results: [
              { site: 'YouTube', type: 'Teaser', official: true, key: 'teaserKey', name: 'Teaser' },
              { site: 'YouTube', type: 'Trailer', official: true, key: 'YoHD9XEInc0', name: 'Official Trailer' }
            ]
          },
          images: { backdrops: [{ file_path: '/inception_backdrop.jpg' }] },
          recommendations: {
            results: [
              {
                id: 157336,
                title: 'Interstellar',
                poster_path: '/interstellar.jpg',
                backdrop_path: '/interstellar_bg.jpg',
                release_date: '2014-11-05',
                vote_average: 8.4,
                genre_ids: [878, 18]
              }
            ]
          }
        });
      }

      if (path === '/trending/tv/week' || path === '/tv/popular' || path === '/tv/airing_today' || path === '/tv/on_the_air' || path === '/tv/top_rated' || path === '/discover/tv' || path === '/search/tv') {
        return jsonResponse({
          page: 1,
          total_pages: 2,
          results: [
            {
              id: 1396,
              name: 'Breaking Bad',
              original_name: 'Breaking Bad',
              overview: 'A chemistry teacher diagnosed with inoperable lung cancer turns to manufacturing meth.',
              poster_path: '/bb_poster.jpg',
              backdrop_path: '/bb_backdrop.jpg',
              first_air_date: '2008-01-20',
              vote_average: 8.9,
              popularity: 240.5,
              genre_ids: [18, 80],
              original_language: 'en'
            }
          ]
        });
      }

      if (path === '/tv/1396') {
        return jsonResponse({
          id: 1396,
          name: 'Breaking Bad',
          original_name: 'Breaking Bad',
          overview: 'A chemistry teacher diagnosed with inoperable lung cancer turns to manufacturing meth.',
          poster_path: '/bb_poster.jpg',
          backdrop_path: '/bb_backdrop.jpg',
          first_air_date: '2008-01-20',
          vote_average: 8.9,
          popularity: 240.5,
          status: 'Ended',
          original_language: 'en',
          genres: [{ id: 18, name: 'Drama' }, { id: 80, name: 'Crime' }],
          networks: [{ name: 'AMC' }],
          external_ids: { imdb_id: 'tt0903747' },
          seasons: [
            { season_number: 1, name: 'Season 1', episode_count: 1, air_date: '2008-01-20' },
            { season_number: 2, name: 'Season 2', episode_count: 1, air_date: '2009-03-08' },
            { season_number: 3, name: 'Season 3', episode_count: 1, air_date: '2010-03-21' },
            { season_number: 4, name: 'Season 4', episode_count: 13, air_date: '2011-07-17' }
          ],
          videos: {
            results: [
              { site: 'YouTube', type: 'Trailer', official: true, key: 'HhesaQXLuRY', name: 'Series Trailer' }
            ]
          },
          credits: { cast: [{ name: 'Bryan Cranston', character: 'Walter White', profile_path: '/bryan.jpg' }] },
          recommendations: { results: [] }
        });
      }

      const seasonMatch = path.match(/^\/tv\/1396\/season\/(\d+)$/);
      if (seasonMatch) {
        const sNum = Number(seasonMatch[1]);
        return jsonResponse({
          season_number: sNum,
          name: `Season ${sNum}`,
          overview: `Season ${sNum} overview`,
          air_date: `200${7 + sNum}-01-20`,
          episodes: [
            {
              episode_number: 1,
              name: sNum === 4 ? 'Box Cutter' : `Episode 1 of S${sNum}`,
              overview: `Synopsis for S${sNum}E1`,
              runtime: 48,
              air_date: `200${7 + sNum}-01-20`,
              still_path: `/bb_s${sNum}_e1.jpg`
            }
          ]
        });
      }

      if (path === '/genre/movie/list') {
        return jsonResponse({ genres: [{ id: 28, name: 'Action' }, { id: 878, name: 'Sci-Fi' }] });
      }
      if (path === '/genre/tv/list') {
        return jsonResponse({ genres: [{ id: 18, name: 'Drama' }, { id: 80, name: 'Crime' }] });
      }
    }

    // AniList GraphQL endpoint
    if (urlStr === 'https://graphql.anilist.co') {
      const payload = JSON.parse(String(init.body || '{}'));
      const queryStr = String(payload.query || '');
      if (queryStr.includes('Media(id: $id')) {
        return jsonResponse({
          data: {
            Media: {
              id: 154587,
              idMal: 52991,
              title: {
                english: 'Frieren: Beyond Journey\'s End',
                romaji: 'Sousou no Frieren',
                native: '葬送のフリーレン'
              },
              format: 'TV',
              status: 'FINISHED',
              description: 'An elf mage reflects on mortality after defeating the Demon King.',
              startDate: { year: 2023, month: 9, day: 29 },
              season: 'FALL',
              seasonYear: 2023,
              episodes: 28,
              duration: 24,
              countryOfOrigin: 'JP',
              genres: ['Adventure', 'Drama', 'Fantasy'],
              averageScore: 91,
              popularity: 310000,
              coverImage: { extraLarge: 'https://cdn.anilist.co/frieren.jpg', large: 'https://cdn.anilist.co/frieren.jpg' },
              bannerImage: 'https://cdn.anilist.co/frieren_banner.jpg',
              trailer: { id: 'Iwr1aLEDpe4', site: 'youtube', thumbnail: '' },
              studios: { nodes: [{ name: 'MADHOUSE' }] },
              characters: {
                edges: [
                  {
                    role: 'MAIN',
                    node: { name: { full: 'Frieren' }, image: { medium: '' } },
                    voiceActors: [{ name: { full: 'Atsumi Tanezaki' } }],
                    dubActors: [{ name: { full: 'Mallorie Rodak' } }]
                  }
                ]
              },
              staff: { edges: [] },
              relations: {
                edges: [
                  {
                    relationType: 'SEQUEL',
                    node: {
                      id: 182255,
                      type: 'ANIME',
                      format: 'TV',
                      title: { english: 'Frieren Season 2', romaji: 'Sousou no Frieren 2nd Season' },
                      startDate: { year: 2026 },
                      averageScore: 88,
                      popularity: 95000,
                      coverImage: { extraLarge: 'https://cdn.anilist.co/frieren2.jpg', large: 'https://cdn.anilist.co/frieren2.jpg' },
                      bannerImage: '',
                      genres: ['Adventure', 'Fantasy']
                    }
                  },
                  {
                    relationType: 'ADAPTATION',
                    node: {
                      id: 999999,
                      type: 'MANGA',
                      format: 'MANGA',
                      title: { english: 'Frieren Manga' }
                    }
                  }
                ]
              },
              recommendations: { nodes: [] }
            }
          }
        });
      }

      // Discover / Search page — intentionally includes a MUSIC PV & a MANGA item to verify strict anime filtering!
      return jsonResponse({
        data: {
          Page: {
            pageInfo: { currentPage: 1, lastPage: 2, hasNextPage: true },
            media: [
              {
                id: 154587,
                idMal: 52991,
                title: { english: 'Frieren: Beyond Journey\'s End', romaji: 'Sousou no Frieren' },
                format: 'TV',
                status: 'FINISHED',
                description: 'An elf mage reflects on mortality.',
                startDate: { year: 2023, month: 9, day: 29 },
                episodes: 28,
                duration: 24,
                countryOfOrigin: 'JP',
                genres: ['Adventure', 'Fantasy'],
                averageScore: 91,
                popularity: 310000,
                coverImage: { extraLarge: 'https://cdn.anilist.co/frieren.jpg', large: 'https://cdn.anilist.co/frieren.jpg' },
                bannerImage: 'https://cdn.anilist.co/frieren_banner.jpg',
                studios: { nodes: [{ name: 'MADHOUSE' }] }
              },
              {
                id: 777001,
                idMal: 0,
                title: { english: 'Game Promo Music PV', romaji: 'Game Promo Music PV' },
                format: 'MUSIC',
                status: 'FINISHED',
                description: 'A promotional music video for a mobile game.',
                startDate: { year: 2024 },
                genres: ['Music'],
                averageScore: 60,
                popularity: 12000,
                coverImage: { extraLarge: '', large: '' }
              },
              {
                id: 777002,
                idMal: 0,
                title: { english: 'Unrelated Manga Entry', romaji: 'Unrelated Manga Entry' },
                format: 'MANGA',
                status: 'FINISHED',
                description: 'Not an anime.',
                startDate: { year: 2024 },
                genres: ['Action'],
                averageScore: 70,
                popularity: 5000,
                coverImage: { extraLarge: '', large: '' }
              }
            ]
          }
        }
      });
    }

    // Jikan episode list
    if (urlStr.startsWith('https://api.jikan.moe/v4/anime/52991/episodes')) {
      return jsonResponse({
        data: [
          { mal_id: 1, title: 'The Journey\'s End', aired: '2023-09-29T00:00:00+00:00' },
          { mal_id: 2, title: 'It Didn\'t Have to Be Magic...', aired: '2023-09-29T00:00:00+00:00' }
        ]
      });
    }

    // Optional Jellyfin Personal Server mock
    if (urlStr.startsWith('https://jellyfin.myhome.example')) {
      const parsed = new URL(urlStr);
      if (parsed.pathname === '/System/Info') {
        return jsonResponse({ ServerName: 'HomeJellyfin', Version: '10.9.11' });
      }
      if (parsed.pathname === '/Users/jf_user_1/Items') {
        return jsonResponse({
          Items: [
            {
              Id: 'jf_item_42',
              Name: 'Big Buck Bunny (4K Master)',
              Type: 'Movie',
              ProductionYear: 2008,
              Overview: 'Open-source Blender short film.',
              ProviderIds: { Tmdb: '10378', Imdb: 'tt1254207' },
              MediaSources: [
                {
                  Id: 'ms_42',
                  Container: 'mp4',
                  MediaStreams: [
                    { Type: 'Video', Height: 2160 },
                    { Type: 'Subtitle', Index: 2, Language: 'eng', DisplayTitle: 'English', Codec: 'vtt' }
                  ]
                }
              ]
            }
          ]
        });
      }
      if (parsed.pathname === '/Items/jf_item_42/PlaybackInfo' || parsed.pathname === '/Users/jf_user_1/Items/jf_item_42') {
        return jsonResponse({
          Id: 'jf_item_42',
          Name: 'Big Buck Bunny (4K Master)',
          Type: 'Movie',
          MediaSources: [
            {
              Id: 'ms_42',
              Container: 'mp4',
              MediaStreams: [
                { Type: 'Video', Height: 2160 },
                { Type: 'Audio', Language: 'eng', DisplayTitle: 'English' },
                { Type: 'Subtitle', Index: 2, Language: 'eng', DisplayTitle: 'English', Codec: 'vtt', IsTextSubtitleStream: true }
              ]
            }
          ]
        });
      }
    }

    return jsonResponse({ error: `Unexpected URL: ${urlStr}` }, 404);
  };

  return { fetchImpl, calls };
}

test('Catalogue API serves TMDB Movies, TMDB TV Series (with lazy seasons), and strictly filtered AniList+Jikan Anime', async () => {
  const mockUpstream = createMockUpstreamFetch();
  const backend = await createCineVaultBackend({
    env: {
      TMDB_READ_TOKEN: 'test_tmdb_bearer_token',
      REQUIRE_PLAYBACK_AUTH: 'true'
    },
    disableFirebase: true,
    fetchImpl: mockUpstream.fetchImpl
  });
  const api = await startServer(backend.handler);

  try {
    // 1. Health reports catalogueApi and personalMediaApi active
    const healthRes = await fetch(`${api.url}/health`);
    assert.equal(healthRes.status, 200);
    const health = await healthRes.json();
    assert.equal(health.catalogueApi, true);
    assert.equal(health.personalMediaApi, true);
    assert.equal(health.metadataProviders.TMDB, true);
    assert.equal(health.metadataProviders.ANILIST, true);

    // 2. Unified Home feed returns distinct Movies, TV Series, and Anime shelves
    const homeRes = await fetch(`${api.url}/api/catalogue/home?category=ALL`);
    assert.equal(homeRes.status, 200);
    const home = await homeRes.json();
    assert.equal(home.tmdbConfigured, true);
    assert.ok(home.shelves.some((s) => s.id === 'movies_trending' && s.items[0].mediaType === 'MOVIE'));
    assert.ok(home.shelves.some((s) => s.id === 'tv_trending' && s.items[0].mediaType === 'SERIES'));
    const animeShelf = home.shelves.find((s) => s.id === 'anime_trending');
    assert.ok(animeShelf, 'Expected anime_trending shelf');
    // MUSIC PV and MANGA items must be filtered out!
    assert.equal(animeShelf.items.length, 1);
    assert.equal(animeShelf.items[0].title, 'Frieren: Beyond Journey\'s End');
    assert.equal(animeShelf.items[0].mediaType, 'ANIME');

    // 3. Movie detail includes official YouTube trailer, cast, and recommendations
    const movieRes = await fetch(`${api.url}/api/catalogue/movies/27205`);
    assert.equal(movieRes.status, 200);
    const movie = await movieRes.json();
    assert.equal(movie.item.mediaType, 'MOVIE');
    assert.equal(movie.trailerUrl, 'https://www.youtube.com/watch?v=YoHD9XEInc0');
    assert.equal(movie.externalIds.imdbId, 'tt1375666');
    assert.ok(movie.credits.some((c) => c.name === 'Leonardo DiCaprio'));
    assert.ok(movie.related.some((r) => r.title === 'Interstellar'));

    // 4. TV detail includes trailer, seasons 1..4, and lazy season 4 endpoint works
    const tvRes = await fetch(`${api.url}/api/catalogue/tv/1396`);
    assert.equal(tvRes.status, 200);
    const tv = await tvRes.json();
    assert.equal(tv.item.mediaType, 'SERIES');
    assert.equal(tv.trailerUrl, 'https://www.youtube.com/watch?v=HhesaQXLuRY');
    assert.equal(tv.seasons.length, 4);

    const s4Res = await fetch(`${api.url}/api/catalogue/tv/1396/season/4`);
    assert.equal(s4Res.status, 200);
    const s4 = await s4Res.json();
    assert.equal(s4.seasonNumber, 4);
    assert.equal(s4.episodes[0].title, 'Box Cutter');

    // 5. Anime detail includes idMal, Jikan episodes, sequel relatedSeasons (excluding MANGA), and Sub/Dub hint
    const animeRes = await fetch(`${api.url}/api/catalogue/anime/154587`);
    assert.equal(animeRes.status, 200);
    const anime = await animeRes.json();
    assert.equal(anime.item.mediaType, 'ANIME');
    assert.equal(anime.externalIds.malId, '52991');
    assert.equal(anime.trailerUrl, 'https://www.youtube.com/watch?v=Iwr1aLEDpe4');
    assert.equal(anime.seasons[0].episodes.length, 28);
    assert.equal(anime.seasons[0].episodes[0].title, 'The Journey\'s End');
    assert.equal(anime.seasons[0].episodes[1].title, 'It Didn\'t Have to Be Magic...');
    assert.equal(anime.relatedSeasons.length, 1);
    assert.equal(anime.relatedSeasons[0].title, 'Frieren Season 2');
    assert.match(anime.audioAvailabilityHint, /Sub.*Dub/i);

    // 6. Strict type separation in unified search
    const movieSearchRes = await fetch(`${api.url}/api/catalogue/search?q=inception&type=MOVIE`);
    assert.equal(movieSearchRes.status, 200);
    const movieSearch = await movieSearchRes.json();
    assert.ok(movieSearch.items.length > 0);
    assert.ok(movieSearch.items.every((it) => it.mediaType === 'MOVIE'));

    const tvSearchRes = await fetch(`${api.url}/api/catalogue/search?q=breaking&type=SERIES`);
    assert.equal(tvSearchRes.status, 200);
    const tvSearch = await tvSearchRes.json();
    assert.ok(tvSearch.items.length > 0);
    assert.ok(tvSearch.items.every((it) => it.mediaType === 'SERIES'));
  } finally {
    api.server.close();
  }
});

test('Personal Media URL validation blocks unsafe schemes, embedded credentials, loopback, and cloud metadata IPs', () => {
  assert.equal(validateUserMediaUrl('https://cdn.example.com/movie/master.m3u8').valid, true);
  assert.equal(validateUserMediaUrl('http://media.example.org/video.mp4').valid, true);

  assert.equal(validateUserMediaUrl('javascript:alert(1)').valid, false);
  assert.equal(validateUserMediaUrl('file:///etc/passwd').valid, false);
  assert.equal(validateUserMediaUrl('https://user:pass@cdn.example.com/video.mp4').valid, false);
  assert.equal(validateUserMediaUrl('http://127.0.0.1:8080/internal.mp4').valid, false);
  assert.equal(validateUserMediaUrl('http://169.254.169.254/latest/meta-data/').valid, false);
  assert.equal(validateUserMediaUrl('http://169.254.169.254/latest/meta-data/', { allowPrivateUrls: true }).valid, false);
  assert.equal(validateUserMediaUrl('http://192.168.1.50:8096/stream.mp4', { allowPrivateUrls: false }).valid, false);
  assert.equal(validateUserMediaUrl('http://192.168.1.50:8096/stream.mp4', { allowPrivateUrls: true }).valid, true);

  const sanitized = sanitizePersonalHeaders({
    'X-Custom-Token': 'abc123',
    'Bad\r\nHeader': 'evil',
    'X-Injected': 'value\r\nEvil: 1'
  });
  assert.deepEqual(sanitized, { 'X-Custom-Token': 'abc123' });
});

test('Personal Media endpoints enforce Firebase Auth (503/401), support authenticated CRUD, and resolve streams + Jellyfin', async () => {
  const mockUpstream = createMockUpstreamFetch();

  // Case A: Firebase Auth not initialized -> returns 503 (fail closed)
  const uninitBackend = await createCineVaultBackend({
    env: { REQUIRE_PLAYBACK_AUTH: 'true' },
    disableFirebase: true,
    fetchImpl: mockUpstream.fetchImpl
  });
  const uninitApi = await startServer(uninitBackend.handler);
  try {
    const res = await fetch(`${uninitApi.url}/api/personal-media/items`);
    assert.equal(res.status, 503);
  } finally {
    uninitApi.server.close();
  }

  // Case B: Firebase Auth active + optional Jellyfin connected
  const mockAuth = {
    async verifyIdToken(token) {
      if (token === 'valid_user_jwt') {
        return { uid: 'uid_alice', email: 'alice@example.com' };
      }
      throw new Error('Invalid token');
    }
  };

  const backend = await createCineVaultBackend({
    env: {
      REQUIRE_PLAYBACK_AUTH: 'true',
      JELLYFIN_BASE_URL: 'https://jellyfin.myhome.example',
      JELLYFIN_API_KEY: 'jf_secret_key',
      JELLYFIN_USER_ID: 'jf_user_1'
    },
    auth: mockAuth,
    db: null, // uses in-memory test bucket in PersonalMediaService
    fetchImpl: mockUpstream.fetchImpl
  });
  const api = await startServer(backend.handler);

  try {
    // Missing token -> 401
    const noAuthRes = await fetch(`${api.url}/api/personal-media/items`);
    assert.equal(noAuthRes.status, 401);

    // Invalid token -> 401
    const badAuthRes = await fetch(`${api.url}/api/personal-media/items`, {
      headers: { Authorization: 'Bearer expired_token' }
    });
    assert.equal(badAuthRes.status, 401);

    // Add a valid user-owned HLS stream
    const addRes = await fetch(`${api.url}/api/personal-media/items`, {
      method: 'POST',
      headers: {
        Authorization: 'Bearer valid_user_jwt',
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({
        title: 'Big Buck Bunny HLS',
        mediaType: 'MOVIE',
        streamUrl: 'https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8',
        subtitleUrl: 'https://cdn.example.com/subtitles/en.vtt'
      })
    });
    assert.equal(addRes.status, 201);
    const added = await addRes.json();
    assert.ok(added.item.id.startsWith('pm_'));
    assert.equal(added.item.format, 'HLS');

    // Reject SSRF metadata URL
    const badAddRes = await fetch(`${api.url}/api/personal-media/items`, {
      method: 'POST',
      headers: {
        Authorization: 'Bearer valid_user_jwt',
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({
        title: 'Bad Stream',
        mediaType: 'MOVIE',
        streamUrl: 'http://169.254.169.254/latest/meta-data/'
      })
    });
    assert.equal(badAddRes.status, 400);

    // List personal media includes both user URL and Jellyfin item
    const listRes = await fetch(`${api.url}/api/personal-media/items`, {
      headers: { Authorization: 'Bearer valid_user_jwt' }
    });
    assert.equal(listRes.status, 200);
    const listJson = await listRes.json();
    assert.equal(listJson.jellyfinConfigured, true);
    assert.ok(listJson.items.some((i) => i.id === added.item.id));
    assert.ok(listJson.items.some((i) => i.id === 'jellyfin_jf_item_42'));

    // Resolve stream sources for user-owned item
    const resolveUserRes = await fetch(`${api.url}/api/personal-media/sources/${encodeURIComponent(added.item.id)}`, {
      headers: { Authorization: 'Bearer valid_user_jwt' }
    });
    assert.equal(resolveUserRes.status, 200);
    const resolvedUser = await resolveUserRes.json();
    assert.equal(resolvedUser.status, PLAYBACK_STATUS.AVAILABLE);
    assert.equal(resolvedUser.sources[0].uri, 'https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8');
    assert.equal(resolvedUser.subtitles.length, 1);

    // Resolve stream sources for Jellyfin item
    const resolveJfRes = await fetch(`${api.url}/api/personal-media/sources/jellyfin_jf_item_42`, {
      headers: { Authorization: 'Bearer valid_user_jwt' }
    });
    assert.equal(resolveJfRes.status, 200);
    const resolvedJf = await resolveJfRes.json();
    assert.equal(resolvedJf.status, PLAYBACK_STATUS.AVAILABLE);
    assert.match(resolvedJf.provider, /Jellyfin/i);
    assert.equal(resolvedJf.sources[0].headers['X-Emby-Token'], 'jf_secret_key');
    assert.equal(resolvedJf.subtitles.length, 1);

    // Delete user-owned item
    const delRes = await fetch(`${api.url}/api/personal-media/items/${encodeURIComponent(added.item.id)}`, {
      method: 'DELETE',
      headers: { Authorization: 'Bearer valid_user_jwt' }
    });
    assert.equal(delRes.status, 200);
  } finally {
    api.server.close();
  }
});

test('JellyfinProvider health check reports unconfigured cleanly when env vars are blank', async () => {
  const provider = new JellyfinProvider();
  const health = await provider.checkHealth();
  assert.equal(health.configured, false);
  assert.equal(health.healthy, false);
});
