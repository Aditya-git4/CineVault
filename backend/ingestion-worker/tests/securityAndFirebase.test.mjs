import test from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';

import { createCineVaultBackend } from '../server.mjs';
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

function createMockMovieBox() {
  return startServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    if (url.pathname === '/health') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({ status: 'ok' }));
    }
    if (url.pathname === '/search') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({
        items: [{ subjectId: 'mb_603', title: 'The Matrix', releaseDate: '1999-03-31', subjectType: 1 }]
      }));
    }
    if (url.pathname === '/play-info-v2/mb_603') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify({
        streams: [{
          id: 'mb_m_1080',
          url: 'https://signed-cdn.example/matrix_1080.m3u8?token=ephemeral_secret_stream_token',
          quality: '1080p',
          format: 'HLS',
          headers: { Authorization: 'Bearer upstream_secret_header_value' }
        }]
      }));
    }
    res.writeHead(404);
    res.end();
  });
}

function createInMemoryFirestore() {
  const store = new Map();
  return {
    store,
    collection(colName) {
      return {
        doc(docId) {
          const key = `${colName}/${docId}`;
          return {
            async get() {
              const data = store.get(key);
              return { exists: Boolean(data), data: () => data };
            },
            async set(payload, opts) {
              const prev = opts?.merge ? (store.get(key) || {}) : {};
              store.set(key, { ...prev, ...payload });
            },
            collection(subName) {
              return {
                doc(subId) {
                  const subKey = `${key}/${subName}/${subId}`;
                  return {
                    async get() {
                      const data = store.get(subKey);
                      return { exists: Boolean(data), data: () => data };
                    },
                    async set(payload, opts) {
                      const prev = opts?.merge ? (store.get(subKey) || {}) : {};
                      store.set(subKey, { ...prev, ...payload });
                    }
                  };
                }
              };
            }
          };
        }
      };
    }
  };
}

test('Firebase Admin misconfigured credentials path reports firebaseReady=false and mode=misconfigured without crashing', async () => {
  const backend = await createCineVaultBackend({
    env: {
      GOOGLE_APPLICATION_CREDENTIALS: '/nonexistent/path/firebase-admin.json',
      FIREBASE_PROJECT_ID: 'cinevault-prod-test',
      FIRESTORE_DATABASE_ID: 'test-db'
    }
  });
  const api = await startServer(backend.handler);

  try {
    const healthRes = await fetch(`${api.url}/health`);
    assert.equal(healthRes.status, 200);
    const health = await healthRes.json();
    assert.equal(health.firebaseReady, false);
    assert.equal(health.firebase.ready, false);
    assert.equal(health.firebase.mode, 'misconfigured');
    assert.equal(health.firebase.credentialsConfigured, true);
    assert.equal(health.firebase.credentialsFileFound, false);
    assert.equal(health.firebase.projectId, 'cinevault-prod-test');
    assert.match(health.firebase.error, /not found/i);

    const pbHealthRes = await fetch(`${api.url}/api/playback/health`);
    assert.equal(pbHealthRes.status, 200);
    const pbHealth = await pbHealthRes.json();
    assert.equal(pbHealth.firebaseReady, false);
    assert.equal(pbHealth.firebase.mode, 'misconfigured');
  } finally {
    api.server.close();
  }
});

test('REQUIRE_PLAYBACK_AUTH=true blocks stateless fallback with HTTP 503 even when NODE_ENV is not production', async () => {
  const mockMovieBox = await createMockMovieBox();
  const backend = await createCineVaultBackend({
    disableFirebase: true,
    env: {
      REQUIRE_PLAYBACK_AUTH: 'true',
      MOVIEBOX_BASE_URL: mockMovieBox.url
    }
  });
  const api = await startServer(backend.handler);

  try {
    // Public reads remain available
    const availRes = await fetch(
      `${api.url}/api/playback/availability/tmdb_movie_603?title=The%20Matrix&releaseYear=1999&mediaType=MOVIE`
    );
    assert.equal(availRes.status, 200);

    // Source resolution must fail closed whenever REQUIRE_PLAYBACK_AUTH=true and fb.auth is unavailable
    const srcRes = await fetch(
      `${api.url}/api/playback/sources/tmdb_movie_603?title=The%20Matrix&releaseYear=1999&mediaType=MOVIE`
    );
    assert.equal(srcRes.status, 503);
    const body = await srcRes.json();
    assert.equal(body.status, PLAYBACK_STATUS.AUTHENTICATION_REQUIRED);
  } finally {
    api.server.close();
    mockMovieBox.server.close();
  }
});

test('Health endpoint distinguishes firebase.mode: stateless and error accurately', async () => {
  // 1. Explicit stateless mode (REQUIRE_PLAYBACK_AUTH=false)
  const statelessBackend = await createCineVaultBackend({
    disableFirebase: true,
    env: { REQUIRE_PLAYBACK_AUTH: 'false' }
  });
  const statelessApi = await startServer(statelessBackend.handler);

  // 2. Firestore connectivity error mode (Admin initialized but listCollections throws)
  const errorBackend = await createCineVaultBackend({
    db: {
      async listCollections() {
        throw new Error('Firestore permission denied or unreachable');
      }
    },
    auth: { async verifyIdToken() { throw new Error('unused'); } },
    env: { FIREBASE_PROJECT_ID: 'cinevault-error-test' }
  });
  const errorApi = await startServer(errorBackend.handler);

  try {
    const sHealth = await (await fetch(`${statelessApi.url}/health`)).json();
    assert.equal(sHealth.firebaseReady, false);
    assert.equal(sHealth.firebase.mode, 'stateless');

    const eHealth = await (await fetch(`${errorApi.url}/health`)).json();
    assert.equal(eHealth.firebaseReady, false);
    assert.equal(eHealth.firebase.mode, 'error');
    assert.match(eHealth.firebase.error, /unreachable/i);
  } finally {
    statelessApi.server.close();
    errorApi.server.close();
  }
});

test('Firebase Auth enforcement on /api/playback/sources/*, owner-only /sync/trigger, rate limiting, and non-wildcard CORS', async () => {
  const mockMovieBox = await createMockMovieBox();
  const mockDb = createInMemoryFirestore();
  const mockAuth = {
    async verifyIdToken(token) {
      if (token === 'valid-viewer-token') {
        return { uid: 'viewer-1', email: 'viewer@example.com', email_verified: true };
      }
      if (token === 'valid-owner-token') {
        return { uid: 'owner-1', email: 'owner@cinevault.app', email_verified: true };
      }
      throw new Error('Invalid Firebase token');
    }
  };
  let ingestCalls = 0;
  const mockIngestor = {
    activeControl: null,
    async runBatch(params) {
      ingestCalls += 1;
      return { ok: true, triggeredByUid: params.triggeredByUid, inserted: 1 };
    },
    requestPause() { return { paused: true }; },
    requestCancel() { return { cancelled: true }; }
  };

  const backend = await createCineVaultBackend({
    db: mockDb,
    auth: mockAuth,
    ingestor: mockIngestor,
    ownerEmail: 'owner@cinevault.app',
    env: {
      NODE_ENV: 'production',
      REQUIRE_PLAYBACK_AUTH: 'true',
      CORS_ALLOWED_ORIGINS: '*, https://admin.cinevault.app',
      RATE_LIMIT_WINDOW_MS: '60000',
      RATE_LIMIT_MAX_REQUESTS: '2',
      RATE_LIMIT_AVAILABILITY_MAX_REQUESTS: '10',
      MOVIEBOX_BASE_URL: mockMovieBox.url,
      MOVIEBOX_AUTH_TOKEN: 'super-secret-moviebox-token',
      TUI_PROVIDER_INTERNAL_TOKEN: 'super-secret-tui-token'
    }
  });
  const api = await startServer(backend.handler);

  try {
    // 1. Connected Firebase status and zero secret leakage on /health
    const healthRes = await fetch(`${api.url}/health`, {
      headers: { Origin: 'https://evil.attacker.example' }
    });
    assert.equal(healthRes.status, 200);
    assert.equal(healthRes.headers.get('access-control-allow-origin'), null, 'Wildcard * must be ignored and untrusted origins rejected');
    const healthText = await healthRes.text();
    assert.equal(healthText.includes('super-secret-moviebox-token'), false);
    assert.equal(healthText.includes('super-secret-tui-token'), false);
    const healthJson = JSON.parse(healthText);
    assert.equal(healthJson.firebaseReady, true);
    assert.equal(healthJson.firebase.mode, 'connected');

    // 2. Exact allowlisted origin receives echoed CORS header
    const allowedRes = await fetch(`${api.url}/health`, {
      headers: { Origin: 'https://admin.cinevault.app' }
    });
    assert.equal(allowedRes.headers.get('access-control-allow-origin'), 'https://admin.cinevault.app');

    // 3. Unauthenticated or invalid token on /api/playback/sources/* -> 401
    const noAuthSrc = await fetch(
      `${api.url}/api/playback/sources/tmdb_movie_603?title=The%20Matrix&releaseYear=1999&mediaType=MOVIE`
    );
    assert.equal(noAuthSrc.status, 401);

    const badAuthSrc = await fetch(
      `${api.url}/api/playback/sources/tmdb_movie_603?title=The%20Matrix&releaseYear=1999&mediaType=MOVIE`,
      { headers: { Authorization: 'Bearer forged-token' } }
    );
    assert.equal(badAuthSrc.status, 401);

    // 4. Valid authenticated Firebase token succeeds (200) up to rate limit, then 429 + Retry-After
    const ok1 = await fetch(
      `${api.url}/api/playback/sources/tmdb_movie_603?title=The%20Matrix&releaseYear=1999&mediaType=MOVIE`,
      { headers: { Authorization: 'Bearer valid-viewer-token' } }
    );
    assert.equal(ok1.status, 200);
    const ok1Json = await ok1.json();
    assert.equal(ok1Json.status, PLAYBACK_STATUS.AVAILABLE);

    const ok2 = await fetch(
      `${api.url}/api/playback/sources/tmdb_movie_603?title=The%20Matrix&releaseYear=1999&mediaType=MOVIE`,
      { headers: { Authorization: 'Bearer valid-viewer-token' } }
    );
    assert.equal(ok2.status, 200);

    const limited = await fetch(
      `${api.url}/api/playback/sources/tmdb_movie_603?title=The%20Matrix&releaseYear=1999&mediaType=MOVIE`,
      { headers: { Authorization: 'Bearer valid-viewer-token' } }
    );
    assert.equal(limited.status, 429);
    assert.ok(Number(limited.headers.get('retry-after')) >= 1, '429 must include Retry-After header');

    // 5. Verify temporary stream URLs and upstream auth headers were NEVER persisted to Firestore
    const serializedDb = JSON.stringify([...mockDb.store.entries()]);
    assert.equal(serializedDb.includes('ephemeral_secret_stream_token'), false, 'Temporary stream URL must never be written to Firestore');
    assert.equal(serializedDb.includes('upstream_secret_header_value'), false, 'Upstream auth header must never be written to Firestore');
    assert.equal(serializedDb.includes('signed-cdn.example'), false, 'CDN stream URI must never be cached in Firestore');

    // 6. Owner-only ingestion enforcement
    const viewerSync = await fetch(`${api.url}/sync/trigger`, {
      method: 'POST',
      headers: {
        Authorization: 'Bearer valid-viewer-token',
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({ provider: 'ANILIST', category: 'ANIME' })
    });
    assert.equal(viewerSync.status, 403);
    assert.equal(ingestCalls, 0);

    const ownerSync = await fetch(`${api.url}/sync/trigger`, {
      method: 'POST',
      headers: {
        Authorization: 'Bearer valid-owner-token',
        'Content-Type': 'application/json'
      },
      body: JSON.stringify({ provider: 'ANILIST', category: 'ANIME' })
    });
    assert.equal(ownerSync.status, 200);
    assert.equal(ingestCalls, 1);
  } finally {
    api.server.close();
    mockMovieBox.server.close();
  }
});
